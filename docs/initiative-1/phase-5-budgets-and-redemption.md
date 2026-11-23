# Initiative 1, Phase 5: Budgets and redemption

## Purpose
Spend campaign budgets so that (1) the campaign total and (2) each user's cap are never exceeded under concurrency,
and (3) a client retry with the same idempotency key returns the original result and never spends twice.
Build both options the plan names, and measure the trade-off.

## Production problem it mirrors
On a sale day, thousands of checkouts hit the same campaign at once. A read-then-write check ("is there budget left?
then subtract") passes for many requests at the same moment, and the campaign overspends. Mobile clients time out and
retry, so the same spend arrives twice. Both are money lost, and they are invisible until finance reconciles.

## What was built (steps S11-S15)
| Piece | Where |
|---|---|
| `BudgetLedger` port, `RejectionReason`, `BudgetRejectedException` (thrown so the transaction rolls back) | `budget/` |
| **Option A** `SqlBudgetLedger`: `UPDATE campaigns ... WHERE status='ACTIVE' AND budget_remaining >= :amt` + conditional upsert on `user_campaign_spend` | `budget/`, V4 migration, ADR 0008 |
| **Option B** `RedisBudgetLedger`: `reserve.lua` (atomic cap + budget check-and-decrement, integer cents), `load.lua` (load once from durable redemptions), `release.lua` | `budget/`, `resources/budget/`, ADR 0009 |
| `RedemptionService`: idempotency (replay / conflict); **claims the key first** (INSERT, then reserve, one transaction); compensation for Redis | `budget/` |
| Redis fencing (S15): generation counter `budget:{c}:gen` bumped by `invalidate`; reservation epoch checked by `release` | `budget/`, Lua |
| `POST /v1/redemptions` with the `Idempotency-Key` header: 201 / 200 replay / 409 / 422 / 404 | `api/` |
| Naive read-then-write ledger, race and throughput experiments (test sources only) | `test/.../budget/` |

## Design decisions and alternatives
- **Check and decrement in one atomic operation** (one SQL statement under a row lock, or one Lua script). Rejected:
  read in Java then write. That is the naive ledger, and it overspent 300% (below).
- **Per-user cap as a counter row** (`user_campaign_spend`, ADR 0008). Rejected: `SUM(redemptions)` (racy, O(n)); `FOR UPDATE` on the campaign.
- **Lock order user row → campaign row** in every transaction, so there are no deadlock cycles.
- **Rejections are exceptions inside the transaction**, so a partial update (cap incremented, budget short) rolls back.
- **Idempotency = pre-check + claim the key first + UNIQUE constraint.** The pre-check handles sequential retries
  cheaply. For concurrent ones the redemption row is INSERTed before the budget is touched, so a twin blocks on the
  unique index until the first transaction ends, then replays it (if it committed) or is evaluated on its own (if it
  rolled back). The first version reserved first; the review proved a twin could then be checked against its own
  winner's spend and return 422 (16 concurrent same-key requests: 9-15 wrongly Rejected). Fixed in S15.
- **Redis warm-up outside the transaction** (`BudgetLedger.prepare`): a load inside the transaction would count the
  request's own uncommitted row (hit during S15: remaining 5.00 instead of 7.50).
- **Rejections are not stored**, so a retry after a rejection is evaluated again (it cannot double-spend).
- **Ledger switch `budget.ledger: sql|redis`.** Default `sql`: the simplest correct option, and nothing is lost on a crash.

## The trade-off, measured (final code, after the review fixes)
2026-11-23 23:58 IST; Apple M4, 10 cores, 16 GB; Docker Desktop 8 GB; PG 16 + Redis 7 via Testcontainers; Hikari max 10.
Command: `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment`.
One hot SYNTHETIC campaign, 3000 operations of 1.00 per run, 1 warm-up + 5 measured runs; ranges over the 5 runs.
Raw data: [data/phase-5-budget-throughput-2026-11-23-after-review.csv](data/phase-5-budget-throughput-2026-11-23-after-review.csv).
| Mode | Ledger | Threads | ops/s | p50 ms | p99 ms |
|---|---|---|---|---|---|
| ledger only | A sql | 8 | 1929-2255 | 2.95-3.49 | 10.8-12.5 |
| ledger only | A sql | 32 | 1842-2022 | 4.93-5.63 | 142-159 |
| ledger only | B redis | 8 | 11078-13206 | 0.58-0.68 | 0.98-1.57 |
| ledger only | B redis | 32 | 15233-18596 | 1.87-2.13 | 4.3-13.2 |
| service (incl. PG insert) | A sql | 8 | 1792-1898 | 3.87-4.05 | 8.95-11.3 |
| service (incl. PG insert) | A sql | 32 | 1571-1755 | 7.37-8.81 | 118-141 |
| service (incl. PG insert) | B redis | 8 | 2702-3171 | 2.46-2.86 | 3.73-9.11 |
| service (incl. PG insert) | B redis | 32 | 3043-3561 | 7.13-8.14 | 37.3-45.6 |
Every run: 0 errors, and money conserved (accepted × 1.00 = budget_total − remaining = SUM(redemptions)).

How to read it:
- Option A gains nothing from 8 → 32 threads on a hot campaign, while p99 grows ~12×. This is *consistent with*
  serialization on the campaign row lock, but the 10-connection Hikari pool is a confound: 32 threads queue on the
  pool too. The experiment does not separate the two (it would need a pool-size sweep). Not measured: [TBD].
- Option B's ledger is ~5-9× faster. End to end it is only ~1.5-2× faster, because both modes write the durable row
  to PostgreSQL through the same pool.
- **Superseded numbers.** S14 measured the pre-review code (reserve before insert). End-to-end SQL was then 668-1184 ops/s
  at 8 threads and fell run over run; after the claim-first reorder it is 1792-1898 and stable. Hypothesis [UNVERIFIED]:
  the hot row lock is now taken last, so it is held for less of each transaction. S14 data:
  [data/phase-5-budget-throughput-2026-11-23.csv](data/phase-5-budget-throughput-2026-11-23.csv).
- These are laptop numbers through the Docker Desktop VM. Do not quote them as production capacity.

Consistency (ADR 0009 table): A has no crash window (one transaction) and a pause takes effect immediately. B:
- A crash between the Redis spend and the commit leaks budget (spent in Redis, never recorded) until a reload. Safe direction.
- **Correction (review wf_7226a8fd-3fc):** my first version claimed B "never overspends" after a reload. That is false.
  The rebuild counts only committed redemptions, so reservations in flight at the instant of an invalidate or a Redis
  loss are forgotten. If they then commit, the campaign overspends by at most the amount in flight at that instant.
  It is bounded but real, and it is not fixed in this design. Production would use reservation-record-first (a committed PENDING row before the Redis spend).
- A stale AOF/RDB restore keeps an old hash, so spent budget becomes spendable again. Runbook: invalidate every campaign after any Redis restart.
- Fixed in S15: `release` after a reload used to credit budget the reload never debited (remaining 13.00 on a 10.00
  campaign). It is now fenced by the epoch. A loader that read PostgreSQL before an invalidate is now refused by the generation check.
- A pause in B needs `invalidate()`. B does not maintain `campaigns.budget_remaining`.

## Failure-driven evidence
`BudgetRaceExperiment`, 2026-11-23 23:34 IST, same hardware; budget 100.00, 400 × 1.00, 32 threads, 5 runs
([data](data/phase-5-budget-race-2026-11-23.csv)):
| Ledger | Accepted | Overspend | Remaining |
|---|---|---|---|
| naive read-then-write | 400 ×5 | **300.00** | 70-89 (wrong: lost updates) |
| A sql | 100 ×5 | 0.00 | 0.00 |
| B redis | 100 ×5 | 0.00 | 0.00 |
Re-run after the review fixes (23:58 IST): identical outcome (naive 400 ×5; sql and redis 100 ×5).
Load-once guard removed from `load.lua` on purpose: 200 cold attempts on a 50.00 budget → **112, 83, 77** accepted (3 runs).

## How to run
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify                                    # contract + service + API tests
mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetRaceExperiment
mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment
curl -s -X POST localhost:8080/v1/redemptions -H 'Idempotency-Key: order-123-attempt' \
  -H 'Content-Type: application/json' -d '{"userId":"u1","campaignId":"<id>","amount":1.00}'
```

## How to verify
`BudgetLedgerContract` (8 scenarios × both ledgers), `RedisBudgetLedgerIT` (+3), `RedemptionServiceIT` (6 × both),
`RedemptionControllerTest` (7). Full suite after S15: unit 71/0, IT 60/0.

## What can go wrong
- **Pausing in B mode** without `invalidate()`: spending continues (a test demonstrates it).
- **Ambiguous commit in B mode:** the insert commits but the client sees an error, then releases the reservation →
  the Redis budget is higher than reality until reload. Reconcile with `budget_total − SUM(redemptions)`.
- **Redis eviction policy** must be `noeviction` for budget keys. An `allkeys-*` policy could evict a campaign hash,
  and the reload from redemptions would then forget unrecorded in-flight reservations (safe direction, but a surprise).
- **A hot campaign on A**: throughput is capped by one row lock (measured above).
- **Very large campaigns on B**: the load script takes every user key at once. It needs batching beyond a few hundred thousand users.

## Where it differs from production
One laptop and synthetic campaigns, no real traffic shape, a single PostgreSQL and a single Redis (no replicas, no
cluster, no failover), Docker Desktop VM networking, a pool of 10. No finance reconciliation job exists here.

## Interview questions
How do two concurrent requests avoid spending the last unit? · Why does a CHECK constraint not catch the naive
overspend? · What does an idempotency key protect against that retries cannot? · Why is Option B faster, and what
does it give up? · How do you enforce a per-user cap atomically? · What is a lost update?

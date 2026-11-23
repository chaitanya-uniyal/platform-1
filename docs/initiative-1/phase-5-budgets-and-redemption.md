# Initiative 1, Phase 5: Budgets and redemption

## Purpose
Spend campaign budgets so that (1) the campaign total and (2) each user's cap are never exceeded under concurrency,
and (3) a client retry with the same idempotency key returns the original result and never spends twice.
Build both options the plan names, and measure the trade-off.

## Production problem it mirrors
On a sale day, thousands of checkouts hit the same campaign at once. A read-then-write check ("is there budget left?
then subtract") passes for many requests at the same moment, and the campaign overspends. Mobile clients time out and
retry, so the same spend arrives twice. Both are money lost, and they are invisible until finance reconciles.

## What was built (steps S11-S14)
| Piece | Where |
|---|---|
| `BudgetLedger` port, `RejectionReason`, `BudgetRejectedException` (thrown so the transaction rolls back) | `budget/` |
| **Option A** `SqlBudgetLedger`: `UPDATE campaigns ... WHERE status='ACTIVE' AND budget_remaining >= :amt` + conditional upsert on `user_campaign_spend` | `budget/`, V4 migration, ADR 0008 |
| **Option B** `RedisBudgetLedger`: `reserve.lua` (atomic cap + budget check-and-decrement, integer cents), `load.lua` (load once from durable redemptions), `release.lua` | `budget/`, `resources/budget/`, ADR 0009 |
| `RedemptionService`: idempotency (replay / conflict), reserve + insert in one transaction, compensation for Redis | `budget/` |
| `POST /v1/redemptions` with the `Idempotency-Key` header: 201 / 200 replay / 409 / 422 / 404 | `api/` |
| Naive read-then-write ledger, race and throughput experiments (test sources only) | `test/.../budget/` |

## Design decisions and alternatives
- **Check and decrement in one atomic operation** (one SQL statement under a row lock, or one Lua script). Rejected:
  read in Java then write. That is the naive ledger, and it overspent 300% (below).
- **Per-user cap as a counter row** (`user_campaign_spend`, ADR 0008). Rejected: `SUM(redemptions)` (racy, O(n)); `FOR UPDATE` on the campaign.
- **Lock order user row → campaign row** in every transaction, so there are no deadlock cycles.
- **Rejections are exceptions inside the transaction**, so a partial update (cap incremented, budget short) rolls back.
- **Idempotency = pre-check + UNIQUE constraint.** The pre-check handles sequential retries cheaply. The constraint
  decides concurrent ones: exactly one insert wins, the losers roll back (SQL) or release (Redis), then replay the winner.
- **Rejections are not stored**, so a retry after a rejection is evaluated again (it cannot double-spend).
- **Ledger switch `budget.ledger: sql|redis`.** Default `sql`: the simplest correct option, and nothing is lost on a crash.

## The trade-off, measured (2026-11-23 23:41 IST; Apple M4, 10 cores, 16 GB; Docker Desktop 8 GB; PG 16 + Redis 7 via Testcontainers; Hikari max 10)
Command: `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment`.
One hot SYNTHETIC campaign, 3000 operations of 1.00 per run, 1 warm-up + 5 measured runs; ranges over the 5 runs.
Raw data: [data/phase-5-budget-throughput-2026-11-23.csv](data/phase-5-budget-throughput-2026-11-23.csv).
| Mode | Ledger | Threads | ops/s | p50 ms | p99 ms |
|---|---|---|---|---|---|
| ledger only | A sql | 8 | 1719-2073 | 3.2-3.9 | 11.2-14.5 |
| ledger only | A sql | 32 | 1760-1820 | 5.8-7.6 | 107-154 |
| ledger only | B redis | 8 | 10370-11521 | 0.65-0.70 | 1.1-2.2 |
| ledger only | B redis | 32 | 14644-17208 | 2.0-2.2 | 5.7-13.6 |
| service (incl. PG insert) | A sql | 8 | 668-1184 | 5.2-9.1 | 24.9-49.8 |
| service (incl. PG insert) | A sql | 32 | 630-1143 | 13.1-32.5 | 176-366 |
| service (incl. PG insert) | B redis | 8 | 3295-3455 | 2.2-2.3 | 3.9-5.0 |
| service (incl. PG insert) | B redis | 32 | 2660-3747 | 2.7-3.7 | 80-146 |
Every run: 0 errors, and money conserved (accepted × 1.00 = budget_total − remaining = SUM(redemptions)).

How to read it:
- Option A does not scale with threads on a hot campaign. Every redemption holds the campaign row lock until commit.
  32 threads only queue longer (p99 grows about 10×). The 10-connection pool adds to the queue.
- Option B removes the row lock. End to end it is roughly 3-5× Option A here, and it is then bounded by the
  PostgreSQL insert and the same pool, which is why its 32-thread p99 also rises.
- Not explained yet [UNVERIFIED]: service-mode SQL at 8 threads fell from 1184 to 668 ops/s across consecutive runs.
- These are laptop numbers through the Docker Desktop VM. Do not quote them as production capacity.

Consistency (ADR 0009 table): A has no crash window (one transaction) and a pause takes effect immediately. B can leak
budget (spent in Redis, never recorded) if the process dies between the reserve and the insert. It leaks in the safe
direction and is repaired by reloading from redemptions. A pause in B needs `invalidate()`. B does not maintain
`campaigns.budget_remaining`.

## Failure-driven evidence
`BudgetRaceExperiment`, 2026-11-23 23:34 IST, same hardware; budget 100.00, 400 × 1.00, 32 threads, 5 runs
([data](data/phase-5-budget-race-2026-11-23.csv)):
| Ledger | Accepted | Overspend | Remaining |
|---|---|---|---|
| naive read-then-write | 400 ×5 | **300.00** | 70-89 (wrong: lost updates) |
| A sql | 100 ×5 | 0.00 | 0.00 |
| B redis | 100 ×5 | 0.00 | 0.00 |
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
`RedemptionControllerTest` (5). Full suite after S13: unit 69/0, IT 52/0.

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

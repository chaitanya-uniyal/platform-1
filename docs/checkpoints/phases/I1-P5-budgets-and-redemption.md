# Phase checkpoint · Initiative 1 › Phase 5 · Budgets and redemption

`Session 2 › Initiative 1 › Phase 5 (of 8)` · steps: [S11](../steps/S11-I1-P5-sql-ledger.md) → [S12](../steps/S12-I1-P5-redis-ledger.md) → [S13](../steps/S13-I1-P5-idempotent-redemptions.md) → [S14](../steps/S14-I1-P5-throughput-experiment.md) → [S15](../steps/S15-I1-P5-review-fixes.md) · prev: [← I1-P4](I1-P4-kafka-write-path.md) · next phase: I1-P6 (not started; waits for the user's "go")
Design doc: [phase-5-budgets-and-redemption.md](../../initiative-1/phase-5-budgets-and-redemption.md) · Status: **complete** at `4d922ac` (code) / `0463fad` (last checkpoint)

## Summary
Campaign budgets and per-user caps are enforced atomically in two interchangeable ways. Option A is one conditional SQL
statement per limit. Option B is one Redis Lua script. Redemptions are idempotent by key. We showed the overspend a
naive version causes, measured A vs B on this laptop, and fixed 14 issues found by an adversarial review. The review
also corrected one false claim in my own docs.

## What was built
`BudgetLedger` port with `SqlBudgetLedger` (V4 `user_campaign_spend`) and `RedisBudgetLedger` (`reserve/load/release.lua`,
generation + epoch fencing); `RedemptionService` (pre-check → claim key → reserve, one transaction; compensation);
`POST /v1/redemptions` (`Idempotency-Key`); `budget.ledger: sql|redis`; contract tests; two experiments.

## Decisions and alternatives
| Decision | Rejected | Where |
|---|---|---|
| Check-and-decrement in one atomic op (SQL `WHERE remaining >= amt` / Lua) | Read in Java, then write (overspent 300%) | ADR 0008/0009, S11 |
| Per-user cap as a counter row with a conditional upsert | SUM(redemptions); FOR UPDATE on the campaign; advisory lock | ADR 0008 |
| Lock order key → user row → campaign row | Any other order (deadlock cycles) | S11, S15 |
| Integer cents in Redis, hash tag `{campaignId}` | Decimals in Lua (doubles); keys in different cluster slots | ADR 0009 |
| Redis authoritative while loaded; rebuilt from durable redemptions | Redis as the only record | ADR 0009 |
| Claim the idempotency key first (INSERT before reserve) | Reserve first (twins wrongly rejected, see S15) | S15 |
| Redis load outside the transaction (`prepare`) | Load inside (double count); REQUIRES_NEW (pool starvation) | S15 |
| Default ledger `sql` | `redis` default (has an unfixed overspend window) | phase doc |

## Errors and fixes
[ERRORS #15-#17](../ERRORS.md): header validation returned 500 (`@Validated`); 9-15 of 16 same-key twins wrongly
rejected + Redis release inventing budget (found by the review, reproduced failure-first); my own reorder causing a
Redis double count (5.00 instead of 7.50).

## Dead ends
- First draft of `invalidate` used `KEYS` (replaced with SCAN before any test).
- S14 end-to-end numbers measured pre-review code and are superseded (kept as history in the phase doc).

## Failure-driven experiments (before → after)
| Experiment | Before | After | Command / date |
|---|---|---|---|
| Naive read-then-write vs atomic, 100.00 budget, 400 × 1.00, 32 threads, 5 runs | naive: **400** accepted, overspend **300.00**, remaining 55-89 (lost updates) | sql and redis: **100** accepted, 0.00 overspend, 0.00 remaining | `-Dit.test=BudgetRaceExperiment`, 2026-11-23 23:29 / 23:34 / 23:58 IST |
| Redis load-once guard removed, 200 cold × 1.00 on 50.00 | **112 / 83 / 77** accepted | 50 | `-Dit.test='RedisBudgetLedgerIT#concurrentFirstUseLoadsTheCampaignOnce'`, 2026-11-23 |
| 16 same-key twins, cap or budget = one spend | **9 / 10 / 15 / 15** wrongly Rejected | 0 (1 Created + 15 Replayed) | `-Dit.test='RedemptionServiceIT,RedisBudgetLedgerIT'`, 23:52 IST → after fix |
| Redis release after invalidate + reload, 10.00 campaign | remaining **13.00** | 9.00 | same |

## Measurements (final code)
Apple M4 10 cores 16 GB, macOS 27.0.1, Docker Desktop 8 GB, PG 16 + Redis 7 via Testcontainers, Hikari max 10,
2026-11-23 23:58 IST, `-Dit.test=BudgetThroughputExperiment`; one hot SYNTHETIC campaign, 5 runs:
| | sql 8t | sql 32t | redis 8t | redis 32t |
|---|---|---|---|---|
| ledger ops/s | 1929-2255 | 1842-2022 | 11078-13206 | 15233-18596 |
| ledger p99 ms | 10.8-12.5 | 142-159 | 0.98-1.57 | 4.3-13.2 |
| end-to-end ops/s | 1792-1898 | 1571-1755 | 2702-3171 | 3043-3561 |
| end-to-end p99 ms | 8.95-11.3 | 118-141 | 3.7-9.1 | 37-46 |
0 errors and money conserved in all runs. Row lock vs pool contention not separated: [TBD].

## Test state (full module suite at phase end)
`mvn -B verify` at `0463fad`, 2026-11-24 00:00 IST, same hardware: **Tests run: 71, Failures: 0, Errors: 0** (unit) and
**Tests run: 60, Failures: 0, Errors: 0** (IT), BUILD SUCCESS, 56.0 s.

## Where it differs from production
A laptop, synthetic campaigns, a single PostgreSQL and a single Redis (no replicas, no cluster, no failover), Docker
VM networking, a pool of 10, no finance reconciliation job, no campaign admin API (so `invalidate` is called by tests,
not by a pause endpoint). Option B's in-flight reload overspend window is real and unfixed here.

## Interview questions this phase answers
How do two concurrent requests avoid spending the last unit? · Why doesn't a CHECK constraint catch the naive bug? ·
What does an idempotency key protect against that retries cannot? · SQL vs Redis: what do you gain and what do you give up? ·
How do you enforce a per-user cap atomically? · What is a fencing token?

## Things to revisit
Reservation-record-first (a PENDING row) for Option B; a pool-size sweep to separate lock vs pool contention; a
reconciliation job (`budget_total − SUM(redemptions)` vs ledger); load.lua batching for very large campaigns; Redis
`noeviction` + restart runbook (Initiative 4).

## Defend it
**1. How do two concurrent requests avoid spending the last unit of budget?**
The check and the decrement are one atomic operation: `UPDATE campaigns SET remaining = remaining − :amt WHERE id = :id AND remaining >= :amt`.
PostgreSQL evaluates the condition under the row lock against the latest committed value, so the second request sees
0.00 and updates 0 rows, which we read as "rejected". In Redis the same check-and-decrement is a Lua script, which Redis runs without interleaving.

**2. Why did the naive version overspend, and why didn't the `CHECK (budget_remaining >= 0)` constraint stop it?**
The naive code reads "1.00 left" in Java and later writes the absolute value "0.00". Many threads read the same 1.00,
all pass the check, and all write 0.00: many spends, one decrement (a "lost update"). Every value it writes is ≥ 0, so
the constraint never fires. In our run it accepted 400 spends on a budget of 100.

**3. What does an idempotency key protect against that retry logic alone cannot?**
Retries are what *cause* duplicates. A client that timed out cannot know whether the first attempt succeeded. The key
lets the server recognise the second attempt as the same request and return the original result instead of spending
again. Under concurrency, the UNIQUE index decides the winner: we insert the row first, so a twin waits, then replays.

**4. Option A (SQL) or Option B (Redis): which would you ship, and why?**
On this laptop B's ledger was about 5-9× faster, because there is no row lock. End to end it was only about 1.5-2×
faster, because both still write the durable row to PostgreSQL. A is simpler and has no crash window: one transaction,
and a pause works instantly. So I'd ship A by default, and use B only for proven hot campaigns where the extra
failure modes (reload windows, invalidation, Redis restarts) are worth the throughput.

**5. What went wrong that a reviewer caught, and what did you learn?**
Concurrent same-key retries could get a 422 when the cap was tight. The twin was checked against its own winner's
spend before reaching the unique insert. My Redis docs also claimed "never overspends" after a reload, and that was
false. Lesson: test at the edges (cap = amount, budget = amount), and treat every "can never happen" in a doc as a claim to verify.

**Easy to get wrong**
1. **Reserving before claiming the key.** It looks harmless, but it breaks idempotency exactly when budget or cap is tight.
2. **Loading cache state inside the same database transaction that has already written.** The load reads your own
   uncommitted row and double-counts it (we hit this: 5.00 instead of 7.50).
3. **Compensating without a fencing token.** After a Redis reload, "give back" what you reserved credits budget the
   rebuilt state never subtracted, so money is invented (we measured 13.00 on a 10.00 campaign).

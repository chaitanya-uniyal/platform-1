# S12 · Initiative 1 › Phase 5 · Option B Redis Lua ledger and the shared ledger contract

`Session 2 › Initiative 1 › Phase 5 › Step S12 (2nd in phase)` · prev: [← S11](S11-I1-P5-sql-ledger.md) · next: [S13 →](S13-I1-P5-idempotent-redemptions.md)
Written 2026-11-23, right after the commit.

## What we did
- `RedisBudgetLedger` with three Lua scripts: `reserve.lua` (an atomic cap + budget check-and-decrement in integer cents),
  `load.lua` (load once from `budget_total − SUM(redemptions)` and per-user SUMs), and `release.lua` (compensation).
- `invalidate(campaignId)` uses SCAN + DEL. It is required on pause or edit, because the script never reads PostgreSQL.
- `BudgetLedger.remaining()` added. The SQL tests became an abstract `BudgetLedgerContract` (8 scenarios) run against both ledgers.
- Redis-only tests: rebuild after losing Redis state, the pause-then-invalidate sharp edge, and concurrent first-use loading.

## Why
The plan asks for both options so their throughput and consistency trade-off can be compared on the same guarantees.

## Commit
`fe80e7d` (2026-11-23 23:36) feat(budget): add Redis Lua budget ledger and a shared ledger contract test. 13 files, +419/−92.

## Tests (relevant to this step)
- `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='*BudgetLedgerIT'` → SqlBudgetLedgerIT **8/0**, RedisBudgetLedgerIT **11/0**.
- Full suite before committing: unit 64/0, IT 40/0, BUILD SUCCESS.

## Failure-driven checks
1. **Load-once guard** removed on purpose (the `EXISTS` line in `load.lua`), then
   `-Dit.test='RedisBudgetLedgerIT#concurrentFirstUseLoadsTheCampaignOnce'` run 3 times (200 cold attempts × 1.00 on a
   50.00 budget, 32 threads): **"expected: 50 but was: 112"**, then 83, then 77. The guard was restored.
2. **Race experiment, all three ledgers.** `-Dit.test=BudgetRaceExperiment`, 2026-11-23 23:34 IST, Apple Silicon 16 GB,
   Docker Desktop, PG 16 + Redis 7. SYNTHETIC scenario: budget 100.00, 400 × 1.00, 32 threads, 5 runs.
| Ledger | Accepted | Overspend | Remaining | ms per run |
|---|---|---|---|---|
| naive | 400 ×5 | **300.00** | 77, 70, 89, 81, 81 | 51-132 |
| Option A sql | 100 ×5 | 0.00 | 0.00 | 137-189 |
| Option B redis | 100 ×5 | 0.00 | 0.00 | 338 (cold), then 27-36 |
These are timings of a race scenario, not a throughput benchmark (that is S14).

## Errors hit
None at runtime. Wrong first draft: `invalidate` used `KEYS` (it blocks Redis); replaced with SCAN before any test ran.

## Decisions
ADR 0009 (integer cents, hash tags, Redis authoritative while loaded, `budget_remaining` not maintained in B mode, mandatory invalidate).

## Next
S13: the redemption service, idempotency keys and `POST /v1/redemptions`.

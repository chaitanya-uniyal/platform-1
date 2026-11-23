# S11 · Initiative 1 › Phase 5 · Option A SQL ledger and the naive-race demonstration

`Session 2 › Initiative 1 › Phase 5 › Step S11 (1st in phase)` · prev: [← S10](S10-housekeeping-checkpoint-system.md) · next: [S12 →](S12-I1-P5-redis-ledger.md)
Written 2026-11-23, right after the commit.

## What we did
- `BudgetLedger` port, `RejectionReason`, `BudgetRejectedException` (thrown so the transaction rolls back), `Money` validation.
- **Option A** `SqlBudgetLedger`: a conditional upsert on the new `user_campaign_spend` table (per-user cap) plus
  `UPDATE campaigns ... WHERE status='ACTIVE' AND budget_remaining >= :amt`, in one transaction, with the row count checked.
- `V4__user_campaign_spend.sql` (ADR 0008, a deviation from the plan's table list).
- Test sources only: `NaiveReadThenWriteLedger` (deliberately broken), `RaceHarness`, `Campaigns` fixture, `BudgetRaceExperiment`.

## Why
Two concurrent requests must never both spend the last unit of budget, or let one user exceed their cap.

## Commit
`dfdbcec` (2026-11-23 23:31) feat(budget): add SQL budget ledger with atomic campaign budget and per-user cap. 13 files, +512.

## Tests (relevant to this step)
- `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=SqlBudgetLedgerIT` → **Tests run: 7, Failures: 0, Errors: 0**.
  Includes: 100 attempts × 1.00 on a 10.00 budget, 32 threads → exactly 10 accepted, remaining 0.00; one user,
  40 attempts, 16 threads, cap 3.00 → exactly 3 accepted.
- Full suite before committing (`mvn -B verify`): unit 64/0, IT 28/0, BUILD SUCCESS.

## Failure-driven experiment: naive vs Option A
`mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetRaceExperiment`, 2026-11-23 23:29 IST,
Apple Silicon arm64 16 GB, Docker Desktop, PostgreSQL 16 (Testcontainers). SYNTHETIC campaign: budget 100.00,
400 attempts × 1.00, distinct users, 32 threads, 5 runs each.
| Ledger | Accepted (5 runs) | Overspend | Remaining afterwards | ms per run |
|---|---|---|---|---|
| naive read-then-write | 400, 400, 400, 400, 400 | **300.00** each | 79.00, 78.00, 55.00, 59.00, 73.00 | 56-132 |
| Option A (SQL) | 100 ×5 | **0.00** | 0.00 ×5 | 163-254 |
The naive ledger's remaining is wrong in the other direction too: lost updates hid most decrements. `CHECK >= 0` never fired.

## Errors hit
None.

## Decisions
ADR 0008 (`user_campaign_spend`). Lock order: user row → campaign row (no deadlock cycles). The naive ledger is never in main code.

## Next
S12: Option B, the Redis Lua ledger; rerun the experiment with all three ledgers.

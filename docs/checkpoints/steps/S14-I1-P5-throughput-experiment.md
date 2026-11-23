# S14 · Initiative 1 › Phase 5 · Option A vs Option B throughput and consistency, measured

`Session 2 › Initiative 1 › Phase 5 › Step S14 (4th in phase)` · prev: [← S13](S13-I1-P5-idempotent-redemptions.md) · next: [S15 →](S15-I1-P5-review-fixes.md)
Written 2026-11-23, right after the commit.

## What we did
- `BudgetThroughputExperiment` (test sources, not in the default build): one hot SYNTHETIC campaign, 3000 ops of 1.00,
  {ledger-only, end-to-end service} × {sql, redis} × {8, 32 threads}, warm-up + 5 runs. Records ops/s, p50/p95/p99 and
  errors, and checks that money is conserved after every run.
- Phase 5 design doc `docs/initiative-1/phase-5-budgets-and-redemption.md`. Raw CSVs saved in `docs/initiative-1/data/`.
  ADR 0009 updated with the measured numbers.

## Why
The plan says: "Build both and record the throughput and consistency trade-off in your notes".

## Commit
`353cbe8` (2026-11-23 23:44) test(budget): measure Option A vs Option B throughput and document phase 5. 6 files, +311/−1.

## Tests / measurement (relevant to this step)
`mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment`, 2026-11-23 23:41 IST,
Apple M4 10 cores 16 GB, Docker Desktop 8 GB, PG 16 + Redis 7 (Testcontainers), Hikari max 10. Ranges over 5 runs:
| Mode | Ledger | Threads | ops/s | p99 ms |
|---|---|---|---|---|
| ledger | sql | 8 / 32 | 1719-2073 / 1760-1820 | 11.2-14.5 / 107-154 |
| ledger | redis | 8 / 32 | 10370-11521 / 14644-17208 | 1.1-2.2 / 5.7-13.6 |
| service | sql | 8 / 32 | 668-1184 / 630-1143 | 24.9-49.8 / 176-366 |
| service | redis | 8 / 32 | 3295-3455 / 2660-3747 | 3.9-5.0 / 80-146 |
0 errors; money conserved in all 40 measured runs.

## Errors hit
None.

## Findings
- SQL gains nothing from 8 → 32 threads on a hot campaign (row lock + pool of 10); p99 grows ~10×.
- End-to-end SQL at 8 threads degraded across runs (1184 → 668 ops/s): cause [UNVERIFIED].

## Next
An adversarial multi-agent review of the whole Phase 5 diff (ultracode). Its confirmed fixes become S15. Then the I1-P5 phase checkpoint.

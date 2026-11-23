# S15 · Initiative 1 › Phase 5 · Fixes from the adversarial review

`Session 2 › Initiative 1 › Phase 5 › Step S15 (5th and last in phase)` · prev: [← S14](S14-I1-P5-throughput-experiment.md) · phase: [I1-P5](../phases/I1-P5-budgets-and-redemption.md)
Written 2026-11-24 (work 2026-11-23 23:47 → 2026-11-24 00:00), right after the commit.

## What we did
Review workflow `wf_7226a8fd-3fc`: 5 read-only lenses, then 2 refuting skeptics per finding, 41 agents in total. It
produced 18 findings: **14 confirmed**, 4 refuted. Fixes:
1. **Claim the key first.** `INSERT redemptions` runs before `ledger.reserve` in the same transaction, so a same-key twin waits on the unique index, then replays.
2. **Redis fencing.** `budget:{c}:gen` is bumped by `invalidate` and checked by `load.lua` (stale loaders are refused).
   `epoch` is stored in the hash, returned by `reserve`, and required by `release`.
3. **`BudgetLedger.prepare()`.** Redis loads before the transaction opens (a fix for a bug the reorder introduced, below).
4. **API.** `HandlerMethodValidationException` keeps the `{field, message}` list; no `Location` header pointing at a
   missing GET; identifiers whitelisted (`Ids.PATTERN`) for both the redeem and evaluate APIs.
5. **Docs corrected.** Option B *can* overspend if a reload happens while reservations are in flight. My ADR said it
   could not, and that was wrong. Now documented as a bounded, unfixed limitation. The pool-size confound is stated, and the S14 numbers are marked superseded.

## Why
The plan's idempotency guarantee ("a client retry with the same key returns the original result") was broken under
concurrency when the cap or budget was tight. The Redis compensation path could invent money.

## Commit
`4d922ac` (2026-11-24 00:00) fix(budget): claim idempotency key before reserving and fence Redis reloads.

## Tests (failure first, then fixed)
| Scenario (16 concurrent same-key requests) | Before: wrongly Rejected | After |
|---|---|---|
| sql, cap = one spend | 9 / 16 | 0 (1 Created, 15 Replayed) |
| sql, budget = one spend | 10 / 16 | 0 |
| redis, cap = one spend | 15 / 16 | 0 |
| redis, budget = one spend | 15 / 16 | 0 |
| Redis release after invalidate + reload (10.00 campaign) | remaining **13.00** | 9.00 |
Before: `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='RedemptionServiceIT,RedisBudgetLedgerIT'`, 2026-11-23 23:52 IST.
After: `mvn -B verify` → **unit 71/0, IT 60/0**, BUILD SUCCESS. Not failure-first: the stale-loader test, the
API tests and the unknown-campaign test (they test new code paths).

## Re-measured (2026-11-23 23:58 IST, Apple M4 16 GB, Docker Desktop)
Race: naive 400 accepted ×5 (overspend 300.00); sql and redis 100 ×5. End-to-end throughput: sql 1792-1898 ops/s
@8 threads (it was 668-1184 before the reorder), redis 2702-3171 @8. All figures are in the phase doc.

## Errors hit
[ERRORS #16, #17](../ERRORS.md). #17: my reorder made the Redis load run inside the transaction and count the
request's own uncommitted row (remaining 5.00 instead of 7.50). Fixed with `prepare()`.

## Decisions
Rejected: loading in REQUIRES_NEW/NOT_SUPPORTED (a second pooled connection per request → pool starvation at max 10).
Not fixed (documented): Option B overspend on a reload during in-flight reservations; stale AOF/RDB restore.

## Next
Phase checkpoint I1-P5. Then stop, as the user instructed.

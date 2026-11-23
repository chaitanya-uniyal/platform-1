# S13 · Initiative 1 › Phase 5 · Idempotent redemptions and `POST /v1/redemptions`

`Session 2 › Initiative 1 › Phase 5 › Step S13 (3rd in phase)` · prev: [← S12](S12-I1-P5-redis-ledger.md) · next: [S14 →](S14-I1-P5-throughput-experiment.md)
Written 2026-11-23, right after the commit.

## What we did
- `RedemptionService`: if the key exists, return the original (**Replayed**), or **KeyConflict** if the payload
  differs. Otherwise `ledger.reserve` + `INSERT redemptions` run in one `TransactionTemplate`. On `DuplicateKeyException`
  (lost the race for the key), roll back or release, then replay the winner. On any other failure after the reserve,
  release it (Redis), and the rollback undoes the SQL spend.
- `BudgetLedger.transactional()`: SQL = true (the rollback undoes the spend); Redis = false (it needs `release`).
- `POST /v1/redemptions` with the `Idempotency-Key` header: 201 + Location / 200 + `Idempotent-Replayed: true` / 409 / 422 + `reason` / 404.
- `budget.ledger: sql|redis` selects the ledger, and startup fails on an unknown name. Metrics: `redemptions{ledger,outcome}`, `redemption.latency{ledger}`.

## Why
Clients retry (timeouts, mobile networks). A retry must return the original result and never spend twice. The plan
names the UNIQUE constraint on `redemptions.idempotency_key` as the safety net.

## Commit
`6172bb1` (2026-11-23 23:40) feat(budget): add idempotent redemption service and POST /v1/redemptions. 17 files, +617.

## Tests (relevant to this step)
`mvn -B verify -Dtest=RedemptionControllerTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RedemptionServiceIT`:
- `RedemptionServiceIT` **12/0**, which is 6 scenarios × {sql, redis}: retry replays the same `redemptionId` and
  spends once; reused key → conflict; **20 concurrent same-key requests → 1 Created + 19 Replayed, 1 row, remaining
  9.00**; a rejection is not stored; an insert failure after the reserve gives the budget back; 100 distinct keys on
  10.00 → exactly 10 rows summing 10.00.
- `RedemptionControllerTest` **5/0**.
- Full suite before committing: unit 69/0, IT 52/0, BUILD SUCCESS.

## Errors hit
[ERRORS #15](../ERRORS.md): a malformed `Idempotency-Key` returned **500**, not 400
(`ConstraintViolationException` from class-level `@Validated`). Fixed by removing `@Validated` (Spring MVC 6.1 built-in
validation returns 400) and mapping `ConstraintViolationException` → 400 as a defence.

## Decisions
- Rejections are not stored, so a retry after a rejection is evaluated again. It can never double-spend.
- The "drop the UNIQUE constraint → duplicate spend" demonstration is left to Initiative 4, scenario c, where the plan puts it.

## Next
S14: an A-vs-B throughput and consistency experiment, the Phase 5 doc, and the ADR update.

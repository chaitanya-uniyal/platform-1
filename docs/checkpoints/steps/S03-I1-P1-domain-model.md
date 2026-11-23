# S03 · Initiative 1 › Phase 1 · Domain model and "first order" semantics

`Session 1 › Initiative 1 › Phase 1 › Step S03 (1 of 1 in phase)` · prev: [← S02](S02-setup-maven-skeleton.md) · next: [S04 →](S04-I1-P2-read-api.md) · phase: [I1-P1](../phases/I1-P1-domain-model.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
- Encoded the user-approved "first order" table in `FirstOrderPolicy`: placed and refunded orders count; cancelled
  orders and unlinked guest orders don't.
- `OrderStateChange`: a snapshot event (`countableOrderCount` + a per-user `version`), not a delta.
- Immutable `Entitlement.apply`, which returns empty for stale or duplicate events. `RepeatTier`: 1-2 BRONZE,
  3-9 SILVER, 10+ GOLD (synthetic thresholds).
- Also in this commit: CLAUDE.md rewritten for the new autonomous working mode.

## Why
A vague "first order" definition causes bugs months later (refund farming). A snapshot plus a version makes later
Kafka processing idempotent and safe when events arrive out of order.

## Commit
`8fee0e0` (2026-11-23 22:33) feat(entitlement): add first-order domain model, semantics ADRs and phase 1 doc. 13 files, +429/−30.

## Files changed
`entitlement/{Entitlement,FirstOrderPolicy,OrderStateChange,OrderStatus,RepeatTier}.java` + 3 test classes,
ADR 0001, ADR 0002, `docs/initiative-1/phase-1-domain-model.md`, `CLAUDE.md`, `PROGRESS.md`

## Tests
Re-run 2026-11-23 ~23:16 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
`EntitlementTest` 8, `FirstOrderPolicyTest` 6, `RepeatTierTest` 8 (+ smoke 1) → **Tests run: 23, Failures: 0, Errors: 0**.

## Errors hit
None.

## Decisions
ADR 0001 (semantics + snapshot events), ADR 0002 (build and structure).

## Next
[S04](S04-I1-P2-read-api.md): the evaluate API.

# Phase checkpoint · Initiative 1 › Phase 1 · Domain model and data design

`Session 1 › Initiative 1 › Phase 1 (of 8)` · steps: [S03](../steps/S03-I1-P1-domain-model.md) · next phase: [I1-P2 →](I1-P2-core-read-api.md)
Design doc: [phase-1-domain-model.md](../../initiative-1/phase-1-domain-model.md) · Status: **complete** at `8fee0e0`

## Summary
Defined what "first order" means, encoded it once, and modelled entitlements as an immutable value updated only by
newer snapshot events. No storage and no API yet.

## What was built
`FirstOrderPolicy`, `OrderStateChange`, `Entitlement` (+ `apply`), `RepeatTier`, `OrderStatus`; the table design for all 7 plan tables (in the doc).

## Decisions and alternatives
| Decision | Rejected alternative | ADR |
|---|---|---|
| Refunds count; cancelled orders and unlinked guest orders don't; scope = this platform, keyed by `user_id` | Refund resets eligibility (allows farming) | 0001 |
| Snapshot event (count + per-user version) | Delta events (results depend on arrival order) | 0001 |
| Per-user sequence as the ordering guard | Timestamps (clock skew, ties) | 0001 |
| Maven, Boot 3.5.16, package-by-feature | Gradle, Boot 4.x, layered packages | 0002 |

## Errors and fixes · Dead ends
None recorded.

## Failure-driven experiments
None planned for this phase.

## Measurements
None (no performance work in this phase). [TBD] n/a.

## Test state (full module suite at phase end)
Re-run 2026-11-23 ~23:15 IST at `8fee0e0`, `mvn -B verify`, Apple Silicon arm64, 16 GB RAM, macOS 27.0.1, Docker Desktop (8 GB), JDK 21.0.8: **Tests run: 23, Failures: 0, Errors: 0**, BUILD SUCCESS.

## Where it differs from production
The product decisions were made by us, not negotiated with stakeholders. The producer of the count and version (the
order service) is simulated later. Tier thresholds are synthetic.

## Interview questions this phase answers
How did you define "first order", and why do refunds count? · Why a snapshot with a version instead of a flag flip? ·
What happens when the same event arrives twice, or a cancel arrives before its placement? · Why is a stale event not an error?

## Revisit
The producer contract must guarantee the count and version are correct (reconciliation idea in Initiative 2). The
guest-to-account linking window is an abuse vector (Initiative 4, fraud).

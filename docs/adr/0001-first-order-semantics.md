# ADR 0001: "First order" semantics and snapshot-style order events

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 1 and Phase 4.

## Context
The plan requires a written decision for each ambiguous case of "first order". A wrong definition causes bugs
months later. The plan also requires out-of-order and duplicate Kafka events to be harmless.

## Decision
Scope: first order **on this platform**, keyed by `user_id` (the only thing we can observe).

| Case | Counts as an order? | Reason |
|------|--------------------|--------|
| Placed | Yes | The discount is consumed at placement. |
| Cancelled | No | The user never received the goods; still "first-time". |
| Refunded | Yes | Otherwise buy-refund-rebuy farms the discount (Initiative 4 fraud pattern). |
| Guest checkout | No, until linked to an account | No `user_id` to key on; linking emits a new state change. |

Encoded once, in `FirstOrderPolicy`, and tested.

The `orders.placed` event carries a **snapshot** (`countableOrderCount`) and a per-user monotonic `version`,
not a delta. The entitlement is derived from the snapshot (`eligible = count == 0`, tier from count) and is
applied only if `event.version > stored.version`.

## Alternatives rejected
- **Delta events** ("order placed" flips a boolean): the result depends on arrival order. A cancel arriving
  before its placement leaves a wrongly ineligible user; a redelivery double-counts. Fixing that needs
  per-order state in the entitlement row.
- **Timestamps as the ordering guard**: clocks differ across producers and ties are ambiguous. A per-user
  sequence from the order service is exact.

## Consequences
- Processing is idempotent and tolerant of reordering by construction.
- The producer (order service) must supply the count and version. In the lab this is a simulated order
  service (Phase 7) and a synthetic event generator.
- A guest who later opens an account can look new until linking; fraud rules handle abuse.
- Tier thresholds (1-2 Bronze, 3-9 Silver, 10+ Gold) are synthetic, product-tunable defaults.

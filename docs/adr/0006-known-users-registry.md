# ADR 0006: A `known_users` table to model "event before the user exists"

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 4 ("Event before user exists. Park it on a retry
topic with a delay instead of dropping it"). **Deviation**: the plan's table list has no user table.

## Context
Entitlement rows are created by the first order event, so "the user exists" needs its own source of truth, otherwise
the case cannot occur and cannot be tested.

## Decision
Add `known_users (user_id PK, created_at)` (migration V3) and `KnownUsers.exists/register`. The consumer throws a
retryable `UserNotYetKnownException` when the user is not registered; the event goes to `orders.placed.retry` and,
after the bounded attempts, to `orders.placed.dlt`. In the lab, registration is done by tests and the synthetic event
generator; in production it would be fed by a user-service event stream.

## Alternatives rejected
- Apply the event anyway: with snapshot events this is harmless for the entitlement, but it hides a real production
  problem (cross-stream ordering between user and order streams) the plan asks us to handle.
- Block the partition until the user appears: one unknown user would stall every other user on that partition.

## Consequences
One extra indexed lookup per event. Events for users who never register end in the DLT with the reason in headers.

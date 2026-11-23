# Initiative 1, Phase 1: Domain model and data design

## Purpose
Define the entities and write the "first order" semantics down before any API or storage exists
(ADR 0001). Implement the pure domain logic and test it.

## Production problem it mirrors
The marketplace's discount depends on a vague phrase, "first order". Teams that skip defining it ship bugs
that surface months later (refund farming, guest/account mismatches). The real fix is a product decision
captured in a design doc, then encoded in one place.

## What exists after this phase
- `FirstOrderPolicy`: which orders count (the approved table in ADR 0001).
- `OrderStateChange`: validated domain view of an order event (snapshot + version).
- `Entitlement`: immutable; `apply(change)` returns the new state or empty if stale/duplicate.
- `RepeatTier`: tier derived from countable order count.
- 23 tests passing (see "How to verify").

## Design decisions and alternatives
1. **Snapshot events, not deltas** (ADR 0001). Idempotent and reorder-tolerant by construction.
2. **Immutable records.** `apply` returns a new value; no shared mutable state, so no locking in the domain.
3. **Empty result means "ignore"**, not an exception. Duplicates and stale events are normal in Kafka
   (at-least-once delivery), so they must not go to the dead-letter topic.
4. **Version 0 = never seen**; real events start at 1. A user with no row is treated as eligible, which
   Phase 3's negative caching builds on.

## Data design (tables are created in Phase 3 via Flyway; money is `NUMERIC(12,2)`)
| Table | Columns / constraints | Notes |
|-------|----------------------|-------|
| `entitlements` | `user_id` PK, `first_order_eligible` bool, `repeat_tier` text, `version` bigint, `updated_at` timestamptz | Access pattern is only get/upsert by user (this is why Initiative 2 can move it to ScyllaDB). |
| `discount_rules` | `rule_id` PK, `type`, `params` JSONB, `priority`, `active_from`, `active_to`, `enabled` | Rules as data, change without deploy. |
| `campaigns` | `campaign_id` PK, `budget_total`, `budget_remaining` CHECK >= 0, `per_user_cap`, `status` | The CHECK is a second safety net behind the conditional update (Phase 5). |
| `redemptions` | `redemption_id` PK, `idempotency_key` UNIQUE, `user_id`, `campaign_id`, `amount`, `created_at` | The unique key is the duplicate-spend backstop. |
| `processed_events` | `event_id` PK, `processed_at` | Consumer idempotency guard (Phase 4). |
| `experiments` | `experiment_id` PK, `name`, `variants` JSONB, `traffic_pct`, `status` | Phase 6. |
| `exposure_log` | `(user_id, experiment_id)` unique, `variant`, `ts` | Unique pair deduplicates exposures. |

## How to run and verify
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
```
Result on 2026-11-23: `Tests run: 23, Failures: 0, Errors: 0` (1 context smoke test, 22 domain tests).

## What can go wrong
- Producer sends a wrong `countableOrderCount`: state is wrong until the next snapshot. Mitigation later:
  reconciliation against the order source (Initiative 2 parity ideas).
- Producer reuses or skips versions: skipped is fine (gaps allowed); reused is dropped as duplicate.
- Guest orders linked late: user looks new for a window (documented trade-off).

## Where it differs from production
Product decisions here were made by us, not negotiated with stakeholders, and the order service does not
exist yet (a simulation arrives in Phase 7). Tier thresholds are synthetic.

## Interview questions this answers
- How did you define "first order", and why do refunds count?
- Why a snapshot with a version instead of an event that flips a flag?
- What happens if the same event arrives twice, or a cancel arrives before the placement?
- Why is an ignored stale event not an error?

# ADR 0008: `user_campaign_spend` counter table for atomic per-user caps

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 5 ("Campaign budgets and per-user caps must be
enforced atomically"). **Deviation**: the plan's table list has no per-user spend table.

## Context
`campaigns.per_user_cap` must hold under concurrency. A check like "SUM(redemptions) for this user + amount <= cap"
followed by an insert is a read-then-write race: two concurrent requests from one user both see room and both spend.

## Decision
Add `user_campaign_spend (user_id, campaign_id, spent)` (Flyway V4). Charge it with one conditional upsert,
`ON CONFLICT ... DO UPDATE SET spent = spent + amt WHERE spent + amt <= cap`, in the same transaction as the campaign
decrement. Zero affected rows means the cap was hit. Lock order is always user row, then campaign row (no deadlock cycles).

## Alternatives rejected
- `SUM(redemptions)` without a lock: racy (the bug above), and O(number of redemptions).
- `SELECT ... FOR UPDATE` on the campaign row before summing: correct, but serializes every user's check on one row
  and makes the hot row lock longer.
- `pg_advisory_xact_lock(hash(user, campaign))` + SUM: correct, but still O(n), and the lock is invisible in the schema.

## Consequences
One extra row per (user, campaign) pair. The Redis option (B) keeps the same counter as a Redis key instead.

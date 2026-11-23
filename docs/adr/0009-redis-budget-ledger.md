# ADR 0009: Option B: Redis Lua budget ledger, and what is authoritative where

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 5, Option B.

## Decision
- One Lua script (`budget/reserve.lua`) checks the per-user cap and the remaining budget and decrements both. Redis runs
  scripts atomically, so there is no read-then-write gap.
- Money is stored as **integer cents** (Lua numbers are doubles; integers are exact up to 2^53; decimals are not).
- Keys: hash `budget:{campaignId}` (`remaining`, `cap`) and `budget:{campaignId}:u:<userId>`. The `{...}` hash tag puts
  them in one Redis Cluster slot, which multi-key scripts require.
- **Authority:** while loaded, Redis is authoritative for "remaining". PostgreSQL `redemptions` is the durable record.
  The campaign is (re)built from `budget_total − SUM(redemptions)` plus per-user SUMs by a load-once script
  (`load.lua`, no-op if already loaded). A test showed that without the guard, concurrent loads overspend: 112/83/77 accepted on a budget of 50.
- `campaigns.budget_remaining` is **not maintained** in B mode (doing so would bring back the row lock that B avoids).
- Pausing or editing a campaign **must** call `invalidate(campaignId)` (SCAN + DEL), because the script never reads PostgreSQL.

## Consistency trade-offs vs Option A
| Risk | Option A (SQL) | Option B (Redis) |
|---|---|---|
| Overspend under concurrency | Impossible (row lock + condition) | Impossible (atomic script) |
| Crash between spend and recording | Impossible (one transaction) | Budget leaks (spent in Redis, no redemption) until reload; safe direction |
| Redis data loss (AOF everysec ≈ 1 s) | n/a | Rebuild from redemptions: no overspend; in-flight spends come back |
| Pause takes effect | Immediately (status in the WHERE) | Only after `invalidate` |
| Hot-campaign throughput (measured S14, laptop) | ledger 1719-2073 ops/s @8 threads, no gain @32; end to end 630-1184 | ledger 10370-17208 ops/s; end to end 2660-3747 (bounded by the PG insert) |

## Alternatives rejected
- `WATCH`/`MULTI` optimistic transactions: retries storm under contention on a hot key.
- `DECRBY`, then check for a negative result and roll back: other clients briefly see a negative budget, and the cap check needs a second key anyway.
- Redis as the only record (no PostgreSQL redemptions): durability is not good enough for money.

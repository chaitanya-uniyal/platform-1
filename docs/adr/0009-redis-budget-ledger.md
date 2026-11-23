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
- **Fencing (S15, after review):** `budget:{c}:gen` is bumped by `invalidate` and never deleted. A loader records it
  before reading PostgreSQL, and `load.lua` refuses (-5) if it moved. The hash stores `epoch = gen`; `reserve` returns
  it; `release` only credits the same epoch.
- **Load outside the redemption transaction** (`prepare`), otherwise SUM sees the request's own uncommitted row.
- `campaigns.budget_remaining` is **not maintained** in B mode (doing so would bring back the row lock that B avoids).
- Pausing or editing a campaign **must** call `invalidate(campaignId)` (SCAN + DEL), because the script never reads PostgreSQL.

## Consistency trade-offs vs Option A
| Risk | Option A (SQL) | Option B (Redis) |
|---|---|---|
| Overspend under concurrency | Impossible (row lock + condition) | Impossible (atomic script) |
| Crash between spend and recording | Impossible (one transaction) | Budget leaks (spent in Redis, no redemption) until reload; safe direction |
| Reload while reservations are in flight (invalidate or Redis loss) | n/a | **Can overspend** by the in-flight amount: the rebuild counts committed rows only. Earlier text here said "no overspend": that was wrong (review wf_7226a8fd-3fc). Not fixed; needs reservation-record-first |
| Stale AOF/RDB restore | n/a | Old hash survives, so spent budget is spendable again; must invalidate all campaigns after a Redis restart |
| Pause takes effect | Immediately (status in the WHERE) | Only after `invalidate` |
| Hot-campaign throughput (measured after S15, laptop) | ledger 1929-2255 ops/s @8 threads, no gain @32; end to end 1571-1898 | ledger 11078-18596 ops/s; end to end 2702-3561 (bounded by the PG insert) |

## Alternatives rejected
- `WATCH`/`MULTI` optimistic transactions: retries storm under contention on a hot key.
- `DECRBY`, then check for a negative result and roll back: other clients briefly see a negative budget, and the cap check needs a second key anyway.
- Redis as the only record (no PostgreSQL redemptions): durability is not good enough for money.

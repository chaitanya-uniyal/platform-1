# Initiative 1, Phase 3: Storage and caching

## Purpose
PostgreSQL is the source of truth (Flyway-managed schema). Redis sits in front using cache-aside, with negative
caching, TTL jitter and single-flight loading. Rules live in a small in-JVM cache refreshed in the background.

## Production problem it mirrors
The first version called the order service on every page view. Reads vastly outnumber writes, so the answer is
precomputed in a store and cached. The cache then creates its own failure modes: stampedes on hot-key expiry,
synchronized expiry, repeated lookups for users with no row, and a cache outage taking the service down.

## Read path
```
evaluate -> CachedRuleCatalog (JVM, no I/O when warm)
         -> CachingEntitlementReader -> Caffeine single-flight -> Redis
                                                                    | miss
                                                                    v
                                                              PostgreSQL -> write back (value, or sentinel if absent)
```

## Design decisions and alternatives
| Concern | Decision | Rejected / trade-off |
|---------|----------|----------------------|
| Pattern | Cache-aside | Write-through couples availability to Redis. |
| Absent users | Sentinel, 30 s TTL | No negative cache = a DB query per request for every new user. Cost: up to 30 s lag unless evicted (Phase 4 evicts). |
| Synchronized expiry | +/-20% TTL jitter | Fixed TTL: mass expiry after a warm-up or flush. |
| Stampede | Caffeine LoadingCache, zero retention | A second cache layer would add staleness; cross-instance needs a lock/lease or XFetch (documented, not built). |
| Redis down | Fall back to DB; 100 ms timeouts | Failing the request makes a cache an availability dependency. |
| Rules | JVM cache, `refreshAfterWrite` 30 s, last-good on refresh failure | Rule changes take up to ~30 s per instance to be visible. |
| Per-item lookups | One entitlement lookup per request, rules cached | 40 lookups = N+1. `EvaluateIoBudgetIT` asserts 0 rule queries and 0 DB entitlement reads once warm. |
| Write invalidation | DELETE, not overwrite | Overwrite lets an older writer clobber a newer value. |

## How to run
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
docker compose -f infra/docker-compose.yml up -d        # postgres (Redis container to be added to compose with the Kafka stack)
mvn -B verify                                           # ITs use Testcontainers; no compose needed
```

## How to verify (run 2026-11-23, Apple Silicon 16 GB, Docker Desktop)
`mvn -B verify`: 62 unit tests + 15 integration tests, 0 failures.
- **Stampede evidence.** `EntitlementCacheIT#concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce` (32 threads, one cold
  key, DB read slowed to 300 ms): with single-flight, `find` called **1** time. With the Caffeine layer bypassed on
  purpose (`return load(userId)`), the same test failed with "Wanted 1 time, but was **32** times". Code restored.
- Negative cache: a row inserted behind the cache stays invisible until eviction (proves no DB read).
- TTLs: values 470-725 s, sentinels 20-37 s, and 50 keys written together got >10 distinct TTLs.
- Rule cache: old value is served while the refresh runs; a failed refresh keeps serving the last good rules.
- Constraints fire: duplicate idempotency key, negative budget, non-positive amount.

## What can go wrong
- Redis flush + traffic spike: every instance reloads; single-flight limits it to one DB query per key per instance.
- A bad rule row in the database: the refresh fails/throws on use; last good rules are kept in the cache, but a cold
  start with a bad row fails. Validate rules when written (future work, noted).
- Negative-cache lag if the consumer's eviction fails: bounded by the 30 s TTL.
- Multi-instance herd: N instances can issue N loads for one key (see ADR 0005).

## Where it differs from production
One Redis and one Postgres on a laptop; no replication lag, no network partitions, no real key distribution. No
latency numbers yet; they come from k6 in Phase 8 ([TBD]).

## Interview questions
- Why cache-aside? What happens when Redis is down?
- What is a cache stampede, how did you prevent it, and what is still unprotected across instances?
- Why jitter TTLs? Why a negative cache, and what does it cost?
- Why delete the key after a write instead of setting it?
- Why a Caffeine cache with zero retention instead of just a ConcurrentHashMap of futures?
- How does `refreshAfterWrite` differ from `expireAfterWrite`, and why does it suit rules?

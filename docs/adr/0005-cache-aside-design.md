# ADR 0005: Redis cache-aside with negative caching, TTL jitter and in-process single-flight

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 3.

- **Cache-aside** (app reads Redis, falls back to PostgreSQL, writes back), not read-through/write-through: Redis
  stays an optional optimisation. Any Redis error degrades to a database read (`entitlement.cache{result=error}`),
  and Lettuce timeouts are 100 ms so a slow Redis cannot become a slow service.
- **Negative caching**: unknown users get a sentinel with a short TTL (30 s). Cost: a user's first order may take up
  to the negative TTL to show up unless the consumer evicts the key (it does, Phase 4).
- **TTL jitter** +/-20% on every write (`Ttl.jittered`) so keys written together do not expire together.
- **Single-flight via Caffeine `LoadingCache` with zero retention**: coalesces concurrent loads of one key, adds no
  second layer of staleness. Proven by test: 32 concurrent cold reads -> 1 DB query; with the cache bypassed on
  purpose the same test shows 32 (a stampede). Per-JVM only; cross-instance needs a Redis lock/lease or
  probabilistic early refresh (documented in the class; not built, to avoid extra failure modes).
- **Invalidate by DELETE after writes, not overwrite**: two writers racing could otherwise leave the older value in
  the cache. A delete forces the next read to reload the committed row.
- **Versioned key prefix `ent:v1:`** lets a value-format change ship without flushing Redis.
- Dependencies: `spring-boot-starter-data-redis` (Lettuce), `caffeine`.

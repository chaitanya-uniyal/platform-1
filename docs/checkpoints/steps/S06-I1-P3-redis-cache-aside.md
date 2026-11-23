# S06 · Initiative 1 › Phase 3 · Redis cache-aside

`Session 1 › Initiative 1 › Phase 3 › Step S06 (2 of 3 in phase)` · prev: [← S05](S05-I1-P3-postgres-flyway.md) · next: [S07 →](S07-I1-P3-rule-cache-io-budget.md) · phase: [I1-P3](../phases/I1-P3-storage-and-caching.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
`CachingEntitlementReader` (@Primary): Redis → PostgreSQL on a miss → write back. Negative sentinel (30 s), TTL
jitter of ±20%, Caffeine single-flight with zero retention, and a database fallback when Redis fails (100 ms timeouts).
Invalidation is a DEL.

## Why
Reads hugely outnumber writes. The cache itself must not cause stampedes, synchronized expiry or outages.

## Commit
`434a9f8` (2026-11-23 22:42) feat(cache): add Redis cache-aside with negative caching, TTL jitter and single-flight loading. 12 files, +496/−1.

## Files changed
`cache/{CacheLookup,CachingEntitlementReader,EntitlementCache,EntitlementCacheProperties,Ttl}.java`, `application.yml`,
`pom.xml` (+data-redis, caffeine), `TestcontainersConfig` (+redis), `TtlTest`, `CachingEntitlementReaderTest`, `EntitlementCacheIT`, ADR 0005

## Tests
Re-run 2026-11-23 ~23:16 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
unit `TtlTest` 3, `CachingEntitlementReaderTest` 3 → unit total **59/0**; IT `EntitlementCacheIT` 5 → IT total **13, Failures: 0, Errors: 0**.

## Failure-driven experiment (at the time, 2026-11-23)
`EntitlementCacheIT#concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce` (32 threads, one cold key, DB read slowed by 300 ms):
- **Before**, with single-flight deliberately bypassed (`return load(userId)`): "Wanted 1 time: But was **32** times".
- **After**, with single-flight: **1** DB query. The code was restored before the commit.

## Errors hit
None besides the intentional experiment.

## Decisions
ADR 0005. Cross-instance single-flight is documented but not built.

## Next
[S07](S07-I1-P3-rule-cache-io-budget.md): rule cache.

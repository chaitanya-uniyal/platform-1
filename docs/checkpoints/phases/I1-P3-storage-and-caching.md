# Phase checkpoint · Initiative 1 › Phase 3 · Storage and caching

`Session 1 › Initiative 1 › Phase 3 (of 8)` · steps: [S05](../steps/S05-I1-P3-postgres-flyway.md) → [S06](../steps/S06-I1-P3-redis-cache-aside.md) → [S07](../steps/S07-I1-P3-rule-cache-io-budget.md) · prev: [← I1-P2](I1-P2-core-read-api.md) · next: [I1-P4 →](I1-P4-kafka-write-path.md)
Design doc: [phase-3-storage-and-caching.md](../../initiative-1/phase-3-storage-and-caching.md) · Status: **complete** at `6602a44`

## Summary
PostgreSQL became the source of truth (Flyway). Redis cache-aside sits in front, with protection against the cache's
own failure modes. Rules are served from the JVM.

## What was built
S05: schema V1 (7 tables + constraints), V2 synthetic rules, `EntitlementRepository` (atomic version-guarded upsert),
`JdbcRuleCatalog`, Testcontainers + Failsafe. S06: `CachingEntitlementReader`, `EntitlementCache`, `Ttl`. S07: `CachedRuleCatalog`, `EvaluateIoBudgetIT`.

## Decisions and alternatives
| Decision | Rejected | ADR |
|---|---|---|
| JdbcClient + explicit SQL | JPA (hides the atomic guards) | 0004 |
| Flyway, no auto-DDL; Testcontainers | Hibernate DDL; H2 (different JSONB/ON CONFLICT semantics) | 0004 |
| Cache-aside, DB fallback on Redis errors | Write-through (Redis becomes an availability dependency) | 0005 |
| Negative sentinel 30 s, ±20% TTL jitter | Uncached misses; fixed TTLs | 0005 |
| Caffeine single-flight, zero retention | A second cache layer; a distributed lock (more failure modes) | 0005 |
| DEL on write | Overwrite (an older writer can clobber a newer value) | 0005 |
| `refreshAfterWrite` rules cache | `expireAfterWrite` (callers would block on reload) | doc |

## Errors and fixes
[ERRORS #6-#8](../ERRORS.md) (constructor ambiguity; wrong Caffeine refresh assumption; ConcurrentModification in the test).

## Dead ends
`*IT` tests silently did not run under Surefire (only 53 tests reported) until Failsafe was added.

## Failure-driven experiments
**Cache stampede** (S06), `EntitlementCacheIT#concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce`, 32 threads on one cold key,
DB read slowed by 300 ms, 2026-11-23, Apple Silicon arm64, 16 GB RAM, macOS 27.0.1, Docker Desktop (8 GB), JDK 21.0.8:
| | DB queries for the key |
|---|---|
| Before (single-flight bypassed on purpose) | **32** |
| After (Caffeine single-flight) | **1** |

**N+1 guard** (S07): `EvaluateIoBudgetIT` asserts 0 rule queries and 0 entitlement DB reads for a warm 40-item request.
The "before" (per-item lookups) was never built, so no before number exists.

## Measurements
Only the counts above. Latency and throughput: [TBD] (Phase 8, k6).

## Test state (full module suite at phase end)
Re-run 2026-11-23 ~23:16 IST at `6602a44`, `mvn -B verify`, Apple Silicon arm64, 16 GB RAM, macOS 27.0.1, Docker Desktop (8 GB), JDK 21.0.8: unit **62/0**, IT **15/0**, BUILD SUCCESS (25 s).

## Where it differs from production
A single Redis and a single Postgres on a laptop: no replication lag, no partitions, no real key distribution.
Single-flight is per JVM only.

## Interview questions this phase answers
Why cache-aside, and what happens when Redis is down? · What is a stampede, how did you stop it, and what is still
unprotected? · Why jitter TTLs? · What does negative caching cost? · Why DEL instead of SET after a write? ·
How does `refreshAfterWrite` differ from `expireAfterWrite`?

## Revisit
Cross-instance single-flight (Redis lease or XFetch); rule validation on write; a cold start with a bad rule row fails.

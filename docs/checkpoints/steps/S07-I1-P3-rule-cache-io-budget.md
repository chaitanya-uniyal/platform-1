# S07 · Initiative 1 › Phase 3 · JVM rule cache and the per-request I/O budget

`Session 1 › Initiative 1 › Phase 3 › Step S07 (3 of 3 in phase, last)` · prev: [← S06](S06-I1-P3-redis-cache-aside.md) · next: [S08 →](S08-I1-P4-kafka-consumer.md) · phase: [I1-P3](../phases/I1-P3-storage-and-caching.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
- `CachedRuleCatalog` (@Primary): Caffeine `refreshAfterWrite` 30 s. The triggering read is never blocked, and
  the last good rules are kept if a refresh fails.
- `EvaluateIoBudgetIT`: once warm, a 40-item request makes 0 entitlement DB reads and 0 rule queries; cold, at most 1 DB lookup.
- Phase 3 doc written.

## Why
Rules are few and hot, so they need no I/O on the hot path. The I/O-budget test makes N+1 regressions fail the build.

## Commit
`6602a44` (2026-11-23 22:44) feat(cache): add JVM rule cache with background refresh and per-request I/O budget test. 7 files, +273/−2.

## Files changed
`cache/{CachedRuleCatalog,RuleCacheProperties}.java`, `application.yml`, `CachedRuleCatalogTest`, `EvaluateIoBudgetIT`,
`docs/initiative-1/phase-3-storage-and-caching.md`, `PROGRESS.md`

## Tests
Re-run 2026-11-23 ~23:17 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
unit `CachedRuleCatalogTest` 3 → unit total **62/0**; IT `EvaluateIoBudgetIT` 2 → IT total **15, Failures: 0, Errors: 0**.

## Errors hit
[ERRORS #6-#8](../ERRORS.md): "No default constructor found" (two constructors); a wrong assumption about Caffeine's
inline refresh ("but was: v2"); `ConcurrentModification` while draining the queued executor.

## Decisions
A rule change takes up to about 30 s per instance to show (accepted for latency; see the Phase 3 doc).

## Next
[S08](S08-I1-P4-kafka-consumer.md): the Kafka write path.

# S05 · Initiative 1 › Phase 3 · PostgreSQL schema, Flyway, repositories

`Session 1 › Initiative 1 › Phase 3 › Step S05 (1 of 3 in phase)` · prev: [← S04](S04-I1-P2-read-api.md) · next: [S06 →](S06-I1-P3-redis-cache-aside.md) · phase: [I1-P3](../phases/I1-P3-storage-and-caching.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
- Flyway `V1` creates all 7 plan tables with constraints; `V2` seeds synthetic rules.
- `EntitlementRepository.upsertIfNewer` uses `ON CONFLICT ... WHERE version < new`; `JdbcRuleCatalog` reads JSONB params.
- Removed the in-memory adapters. Credentials come from env vars, with a `local` profile. Compose has postgres.
- Testcontainers PostgreSQL; Failsafe runs `*IT` classes.

## Why
PostgreSQL is the source of truth. Making "apply only if newer" atomic in SQL means racing writers cannot regress state.

## Commit
`ce781ef` (2026-11-23 22:40) feat(storage): add PostgreSQL schema via Flyway, entitlement and rule repositories, Testcontainers ITs. 17 files, +436/−51.

## Files changed
`V1__initial_schema.sql`, `V2__seed_default_rules.sql`, `EntitlementRepository`, `JdbcRuleCatalog`,
`application.yml`, `application-local.yml`, `pom.xml` (+jdbc, postgresql, flyway, testcontainers, failsafe),
`TestcontainersConfig`, `SchemaConstraintsIT`, `EntitlementRepositoryIT`, `infra/docker-compose.yml`, ADR 0004

## Tests
Re-run 2026-11-23 ~23:16 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
unit **53/0 failures**; IT: `SchemaConstraintsIT` 4, `EntitlementRepositoryIT` 4 → **8, Failures: 0, Errors: 0**.

## Errors hit
Wrong assumption: the first run reported only 53 tests, because Surefire skips `*IT` classes and the ITs had silently
not run. Added the Failsafe plugin.

## Decisions
ADR 0004: JdbcClient instead of JPA; Flyway, never auto-DDL; Testcontainers instead of H2; seed rules are synthetic.

## Next
[S06](S06-I1-P3-redis-cache-aside.md): Redis.

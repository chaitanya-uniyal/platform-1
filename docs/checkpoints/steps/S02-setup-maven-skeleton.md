# S02 · Setup · Maven multi-module skeleton

`Session 1 › Setup (before Initiative 1) › Step S02 (2 of 2 in Setup)` · prev: [← S01](S01-setup-plan-and-rules.md) · next: [S03 →](S03-I1-P1-domain-model.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
Parent `pom.xml` (Spring Boot 3.5.16 parent, Java 21, packaging pom) and module `discount-service` with an
application class and a context-loads smoke test. Empty `infra/` and `docs/adr/` placeholders.

## Why
One parent POM pins Java and every dependency version (Spring Boot BOM), so modules added in later initiatives cannot
drift onto clashing versions. The smoke test fails the build early if Spring wiring breaks.

## Commit
`162dcda` (2026-11-22 23:51) Add Maven multi-module skeleton with discount-service smoke test. 8 files, +99/−3.

## Files changed
`pom.xml`, `discount-service/pom.xml`, `DiscountServiceApplication.java`, `DiscountServiceApplicationTests.java`,
`CLAUDE.md` (run commands), `PROGRESS.md`, `docs/adr/.gitkeep`, `infra/.gitkeep`

## Tests
Re-run 2026-11-23 ~23:16 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
`DiscountServiceApplicationTests` 1 test → **Tests run: 1, Failures: 0, Errors: 0**. BUILD SUCCESS (4 s).

## Errors hit
None.

## Decisions
Maven over Gradle; Spring Boot 3.5.16 over 4.2.0; package-by-feature; modules added only when their initiative
starts. All user-approved, recorded later in ADR 0002.

## Next
[S03](S03-I1-P1-domain-model.md): Initiative 1 starts.

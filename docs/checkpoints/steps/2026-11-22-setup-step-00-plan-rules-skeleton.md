# Step checkpoint: Setup, step 00: plan, rules, Maven skeleton

Date of work: 2026-11-22 · Checkpoint written: 2026-11-23 (dry run of the checkpoint system, after the fact)
Sources: git history + LIVE-LOG.md ([RECONSTRUCTED] section; the log did not exist when this step happened).

## What we did
- Committed the plan, working rules (CLAUDE.md), progress tracker (PROGRESS.md) and .gitignore.
- Created the Maven multi-module skeleton: parent `pom.xml` (Spring Boot 3.5.16 parent, Java 21) and module
  `discount-service` with an application class and a context-loads smoke test.

## Why (production reason)
One parent POM pins Java and every dependency version (Spring Boot BOM), so modules added in later initiatives cannot
drift onto clashing versions. The smoke test fails the build early if Spring wiring breaks.

## Commits
- `e3e51e8` Add project plan, working rules and progress tracker (4 files, +573)
- `162dcda` Add Maven multi-module skeleton with discount-service smoke test (8 files, +99/−3)

## Files changed (git show --stat)
.gitignore, CLAUDE.md, PROGRESS.md, docs/PLAN.md, pom.xml, discount-service/pom.xml,
discount-service/src/main/java/com/platform1/discount/DiscountServiceApplication.java,
discount-service/src/test/java/com/platform1/discount/DiscountServiceApplicationTests.java, docs/adr/.gitkeep, infra/.gitkeep

## Tests
- At the time (2026-11-22, from session transcript): `mvn -B verify` → `Tests run: 1, Failures: 0, Errors: 0`, BUILD SUCCESS, Java 21.0.8.
- Re-run now at HEAD `0b76c86` (2026-11-23 23:10 IST, Apple Silicon arm64, 16 GB, macOS 27.0.1, Docker Desktop):
  `mvn -B verify -Dtest=DiscountServiceApplicationTests -DskipITs -Dsurefire.failIfNoSpecifiedTests=false`
  → `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`, BUILD SUCCESS, 12.3 s. (Note: at HEAD this test now starts
  Postgres/Redis/Kafka Testcontainers; at 162dcda it had no dependencies.)

## Errors hit
None in this step. Environment finding: default `java` is 17; JDK 21 selected via `JAVA_HOME` (see LIVE-LOG).

## Decisions / ADRs
Maven over Gradle, Spring Boot 3.5.16 over 4.2.0, package-by-feature, modules added per initiative → ADR 0002
(written later, in 8fee0e0). Initial commit before the skeleton (user approved).

## Next step
Initiative 1, Phase 1 (done since: 8fee0e0). Checkpoints for Phases 1-4 have not been written yet.

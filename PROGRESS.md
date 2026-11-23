# Progress

Plan: `docs/PLAN.md`. Rules: `CLAUDE.md`. Mode: autonomous lead engineer since 2026-11-23 (quizzes only on request).

## Status
- [x] Setup: plan read, CLAUDE.md, PROGRESS.md, Maven multi-module skeleton (Spring Boot 3.5.16, Java 21)

## Checkpoints
- Entry point: `docs/checkpoints/INDEX.md` (vocabulary + start→finish roadmap).
- Written: steps S01-S10, phases I1-P1..I1-P4, Session 1 (log + continuation prompt). Session 2 in progress; last step S15.
- Not yet: Initiative 1 retrospective (written when all 8 phases are done).

## Initiative 1: Discount Service (module `discount-service`)
- [x] Phase 1: Domain model and data design (ADR 0001, 0002) — `docs/initiative-1/phase-1-domain-model.md`
- [x] Phase 2: Core read API (ADR 0003) — `phase-2-core-read-api.md`
- [x] Phase 3: Storage and caching (ADR 0004, 0005) — `phase-3-storage-and-caching.md`; stampede demo 32 -> 1 DB reads
- [x] Phase 4: Write path through Kafka (ADR 0006, 0007) — `phase-4-kafka-write-path.md`
- [x] Phase 5: Budgets and redemption (ADR 0008, 0009) — `phase-5-budgets-and-redemption.md`; naive overspend 300.00 → 0; review fixes S15
- [ ] Phase 6: Experimentation  <-- NEXT (waits for user's go)
- [ ] Phase 7: Rollout machinery
- [ ] Phase 8: Load testing and tuning (needs `brew install k6`)

Last verified build (2026-11-24 00:00 IST): `mvn -B verify` -> 71 unit tests + 60 integration tests, 0 failures.

## Initiative 2 / 3a / 4
Not started. (3b, 3c stretch: ask the user first.)

## Environment (checked 2026-11-22/23)
- Default `java` on PATH is 17. JDK 21.0.8 at /Library/Java/JavaVirtualMachines/jdk-21.jdk.
  Always: `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`; run jars with `$JAVA_HOME/bin/java`.
- Docker 29.9.3 (Docker Desktop, 8 GB, 10 CPU), Compose v5.7.1, Maven 3.9.12, git 2.50.1, Node 24. k6 absent.
- Hardware: Apple Silicon (arm64), 16 GB RAM.

## Open issues / follow-ups
- `processed_events` retention job not built (Phase 4 follow-up).
- DLT replay tool not built (operational follow-up).
- Option B (Redis ledger): reload during in-flight reservations can overspend by the in-flight amount (unfixed; needs reservation-record-first)
- No reconciliation job (budget_total − SUM(redemptions) vs ledger); no campaign admin API calling invalidate()
- Kafka image pinned to `apache/kafka:3.8.1` (3.9.0 fails under Testcontainers 1.21.4; ADR 0007).
- Rule validation at write time (bad rule params currently fail at evaluation; Phase 3 note).
- Same-type, same-priority rules tie nondeterministically (enforce distinct priorities when rule writes exist).
- No CI (GitHub Actions), Dockerfile or coverage floor yet. Add when first needed (latest: Phase 8 / Initiative 4).
- No Prometheus/Grafana in compose yet (needed by Phase 7 shadow-mismatch metric / Phase 8 tuning).

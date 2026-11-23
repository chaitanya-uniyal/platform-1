# Progress

Plan: `docs/PLAN.md`. Rules: `CLAUDE.md`.

## Status
- [x] Setup: read plan, CLAUDE.md, PROGRESS.md
- [ ] Setup: environment ready (JDK 21 installed but not default; k6 missing until Phase 8)
- [x] Setup: repo skeleton approved and built (Maven multi-module, Spring Boot 3.5.16; `mvn verify` green on JDK 21)

## Initiative 1: Discount Service
- [x] Phase 1: Domain model and data design (ADR 0001, 0002; 23 tests green)
- [x] Phase 2: Core read API (ADR 0003; 53 tests green; verified with a real curl run)
- [x] Phase 3: Storage and caching (ADR 0004, 0005; 62 unit + 15 IT green; stampede shown 32 -> 1)
- [ ] Phase 4: Write path through Kafka
- [ ] Phase 5: Budgets and redemption
- [ ] Phase 6: Experimentation
- [ ] Phase 7: Rollout machinery
- [ ] Phase 8: Load testing and tuning

## Initiative 2 / 3a / 4
Not started. (3b, 3c stretch: ask first.)

## Environment (checked 2026-11-22)
- Java: default is 17.0.17; JDK 21.0.8 is installed at /Library/Java/JavaVirtualMachines/jdk-21.jdk (set JAVA_HOME)
- Docker 29.9.3 present
- Maven 3.9.12 present; Gradle absent
- git 2.50.1; Node 24; k6 absent
- Hardware: Apple Silicon (arm64), 16 GB RAM, Docker Desktop 8 GB

## Open issues
- JDK 21 must be selected per shell: export JAVA_HOME=$(/usr/libexec/java_home -v 21)

## Mode
Autonomous lead-engineer mode since 2026-11-23 (see CLAUDE.md). Quizzes only on request.

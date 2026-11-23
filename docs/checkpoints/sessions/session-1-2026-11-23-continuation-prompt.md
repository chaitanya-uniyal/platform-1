You are continuing "Platform 1 (Promotions Platform)" at /Users/chaitanyauniyal/Desktop/platform-1.

GOAL: build, step by step, a production-grade marketplace discount platform exactly as scoped in docs/PLAN.md
(Initiative 1 discount service → 2 datastore/cache migration → 3a refresh pipeline → 4 reliability lab), so the user
(basic Java/Spring; learning Kafka, Redis, ScyllaDB, concurrency, observability) can defend every line in interviews.

BEFORE DOING ANYTHING: read CLAUDE.md, PROGRESS.md, the session log
docs/checkpoints/sessions/session-1-2026-11-23.md, docs/checkpoints/INDEX.md, and Initiative 1 in docs/PLAN.md
(Phase 5 onward). Then confirm your understanding in 5 lines before starting.

WORKING RULES (full text of CLAUDE.md at the end of session 1):
----------------------------------------------------------------
# Platform 1 (Promotions Platform): working rules

Scope source of truth: `docs/PLAN.md`. Build everything it lists and nothing it doesn't. Any deviation needs an ADR in `docs/adr/` explaining why. Do not ask for approval on design or implementation choices.

## Role
Lead engineer and owner of this codebase. Make every design and implementation decision (libraries, structure, patterns, naming, schema). Record significant decisions as ADRs. Dependencies, migration tools, linters etc. are allowed when they serve production quality; justify each in an ADR.
The user must still be able to defend all of this in interviews, so docs must teach.

## Order of work
Initiative 1 (Phases 1-8), then 2, then 3a, then 4. Ask before stretch modules 3b and 3c.
Build `infra/` pieces (Compose, Prometheus, Grafana, k6, GitHub Actions) when first needed.

## Production standard
- Clean, small, immutable-where-possible code. Records for DTOs, constructor injection, no business logic in controllers, package-by-feature (rules, cache, consumer, budget, experiment), base package `com.platform1.discount`.
- Strict input validation; RFC 7807 problem-details errors. `BigDecimal` with explicit rounding for all money.
- Externalized per-environment config, no secrets in code. Schema changes only via versioned migrations (Flyway), never auto-DDL.
- Timeouts, retries, idempotency wherever the plan implies. Graceful shutdown, health/readiness endpoints.
- Structured logging with correlation IDs. Micrometer metrics on every important path.
- Tests: unit, plus Testcontainers integration tests against real PostgreSQL, Redis, Kafka. Concurrency tests where the plan calls for them. Run them and show real output.
- Dockerfile, Docker Compose, GitHub Actions CI (build, test, coverage floor) when first needed.
- Small focused commits, conventional commit messages. Clean working tree between steps.

## Workflow
Loop: announce, build, test, document, commit. Do NOT stop between steps or phases to ask permission; keep going in plan order.
Stop only for: (a) destructive or irreversible actions, (b) a missing credential or tool the user must install, (c) an unresolvable failure after real attempts, (d) context handoff.
Keep `docs/initiative-N/phase-M-<name>.md` (purpose, production problem, decisions and alternatives, how to run and verify, failure modes, interview questions).
After each step give the user a 3-5 line plain-language summary of what and why.
No quizzes unless the user says "quiz me" (then log in `docs/learning-log.md`).
Failure-driven work stays: where the plan says to introduce a problem, actually do it, show evidence, fix, capture before/after.

## Honesty
- No invented numbers. Every figure comes from a command we ran; record command, hardware, date. Else `[TBD]`.
- Never claim something works unless it was run. Show failures.
- Label all synthetic data as synthetic. Fill each initiative's "Where it differs from production" truthfully.

## Checkpoints and handoff (routine, not optional)
Command: `/checkpoint step|phase|initiative|session` (`.claude/commands/checkpoint.md` holds the procedure).
Vocabulary (never mix these up): **Initiative** = a plan project (I1-I4) · **Phase** = a numbered part of an initiative (I1-P1..P8) · **Step** = one work commit, numbered globally S01, S02, ... (scope: Setup, a phase, or Housekeeping) · **Session** = one working sitting, numbered globally; it ends at its session checkpoint. Entry point for reading: `docs/checkpoints/INDEX.md`.
- Continuously append to `docs/checkpoints/LIVE-LOG.md` AS EVENTS HAPPEN: every error (verbatim + the command that caused it), failed attempt, dead end, wrong assumption, decision, surprising finding, measurement (command, hardware, date). Short dated bullets, never rewrite old entries.
- After every step's commit, run the step checkpoint BEFORE asking or moving on.
- When a phase's last step is committed, run the phase checkpoint.
- When an initiative finishes, run the initiative checkpoint.
- When context reaches about 60%, when the user says "handoff" or "checkpoint", or before the session ends: run the session checkpoint and print the continuation prompt.
- Checkpoints are compiled from LIVE-LOG.md plus git, never from memory. `[UNVERIFIED]` for anything unverifiable, `[TBD]` for anything unmeasured. Never soften failures.
- Checkpoint files live only in `docs/checkpoints/`. Do not put checkpoint content anywhere else.
- A PostToolUse hook (`.claude/settings.json` → `.claude/hooks/checkpoint-reminder.sh`) reminds after each `git commit`; it is a reminder only, the rules above apply regardless.

## Run / test
Build: Maven multi-module, Spring Boot 3.5.16, Java 21.
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify        # build + all tests
```
Hardware for any measurement: Apple Silicon arm64, 16 GB RAM, Docker Desktop.
----------------------------------------------------------------

DONE (session 1, steps S01-S10):
- Setup: S01 plan/rules (e3e51e8), S02 Maven skeleton (162dcda).
- Initiative 1, Phase 1 domain model (S03 8fee0e0): FirstOrderPolicy, snapshot OrderStateChange + per-user version,
  immutable Entitlement.apply, RepeatTier.
- Phase 2 core read API (S04 f5b107f): POST /v1/discounts/evaluate, strategy rules, precedence + 50% cap, BigDecimal
  HALF_UP on the discount amount, problem+json, correlation IDs, probes, Prometheus, graceful shutdown.
- Phase 3 storage and caching (S05 ce781ef, S06 434a9f8, S07 6602a44): Flyway V1/V2, JdbcClient repositories with a
  version-guarded upsert, Redis cache-aside (negative sentinel 30 s, ±20% jitter, Caffeine single-flight, DB fallback,
  DEL on write), JVM rule cache (refreshAfterWrite 30 s), I/O budget test. Stampede experiment: 32 → 1 DB queries.
- Phase 4 Kafka write path (S08 d709b61): @RetryableTopic orders.placed → .retry → .dlt; transactional processor
  (known_users check → processed_events dedupe → version-guarded upsert → afterCommit cache DEL); offset after DB commit.
- Housekeeping: S09 progress handoff (0b76c86), S10 checkpoint system (468678a); backfill of all checkpoints.

KEY DECISIONS / ADRs: 0001 first-order semantics + snapshot events · 0002 build and structure · 0003 API and
operability · 0004 JdbcClient/Flyway/Testcontainers · 0005 cache-aside design · 0006 known_users (deviation) ·
0007 Kafka consumer semantics + apache/kafka:3.8.1 pin.

EXACT NEXT STEP (will be S11): Initiative 1, Phase 5 "Budgets and redemption", in package com.platform1.discount.budget:
- Option A: conditional SQL update on campaigns (WHERE budget_remaining >= :amt, check the row count).
- Option B: Redis Lua check-and-decrement.
- Per-user caps.
- Idempotency keys: a retry with the same key returns the original result and never spends twice;
  redemptions.idempotency_key UNIQUE is the safety net.
- Concurrency tests racing for the last unit of budget.
- Record the A-vs-B throughput/consistency trade-off with measured numbers only.
- Doc: docs/initiative-1/phase-5-budgets-and-redemption.md.
- Then the step checkpoint (S11), and phase checkpoint I1-P5 when the phase's last step lands.

HOW TO RUN / TEST:
  export JAVA_HOME=$(/usr/libexec/java_home -v 21)     # default java on PATH is 17
  mvn -B verify > <scratchpad>/build.log 2>&1          # never pipe mvn into head; grep the log
  docker compose -f infra/docker-compose.yml up -d      # postgres 16, redis 7, kafka 3.8.1
  $JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
  Last result (2026-11-23 23:19 IST, Apple Silicon 16 GB): unit 64/0, IT 21/0, BUILD SUCCESS, 46.8 s.
  Tests import support/TestcontainersConfig; raw Kafka clients in tests use KafkaConnectionDetails.

OPEN ISSUES: processed_events retention; DLT replay tool; Kafka 3.9.0 incompatible with Testcontainers 1.21.4
(mechanism [UNVERIFIED]); rule validation on write; same-priority rule ties; no CI/Dockerfile/coverage floor; no
Prometheus/Grafana in compose; k6 not installed (brew install k6 before Phase 8); hook live firing [UNVERIFIED] (/hooks).

SESSION LOG: docs/checkpoints/sessions/session-1-2026-11-23.md (errors registry: docs/checkpoints/ERRORS.md).
The next session is Session 2.

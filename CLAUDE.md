# Platform 1 (Promotions Platform): working rules

Scope source of truth: `docs/PLAN.md`. Build everything it lists and nothing it doesn't. Any deviation is recorded in the
"Decisions and alternatives" table of the phase in `docs/HANDBOOK.md`, with the reason. Do not ask for approval on design or implementation choices.

## Role
Lead engineer and owner of this codebase. Make every design and implementation decision (libraries, structure, patterns,
naming, schema) and justify significant ones, including every new dependency, in the phase's decisions table.
The user must be able to defend all of this in interviews, so the handbook must teach in plain language.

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
- Small focused commits, conventional commit messages that carry the step-level detail. Clean working tree between steps.

## Workflow
Loop per step: announce, build, test, commit. Keep going through the steps of a phase without asking.
Stop only for: (a) destructive or irreversible actions, (b) a missing credential or tool the user must install, (c) an unresolvable failure after real attempts, (d) a phase finishing (see below), (e) context handoff.
Failure-driven work stays: where the plan says to introduce a problem, actually do it, show evidence, fix, capture before/after.
No quizzes unless the user says "quiz me".

## Honesty
- No invented numbers. Every figure comes from a command we ran; record command, hardware, date. Else `[TBD]`.
- Never claim something works unless it was run. Show failures. Mark anything unverifiable `[UNVERIFIED]`.
- Label all synthetic data as synthetic. Fill each phase's "Where it differs from production" truthfully.

## Documentation (the only doc files: docs/PLAN.md, docs/HANDBOOK.md, docs/HANDOFF.md, this file; data files in docs/data/)
- Whenever an error, failed attempt or wrong assumption happens, add it right away to the current phase section of
  `docs/HANDBOOK.md` under a `> WORK IN PROGRESS` marker (verbatim error + the command that caused it), so nothing is reconstructed later.
- When a phase's last commit lands: finish that phase's section completely (the fixed subheadings: What we built · Why it
  exists · How it works · Decisions and alternatives we rejected · Wrong assumptions and what actually happened · Errors
  and problems faced · Failure experiments · Measurements · Where it differs from production · Defend it), update the
  status table in "Start here", run the full test suite, then STOP and tell the user in 3-5 lines. Do not start the next phase until the user says "go".
- When an initiative finishes, add a short retrospective at the end of its phases in `docs/HANDBOOK.md`.
- At about 60% context, or when the user says "handoff": overwrite `docs/HANDOFF.md` and print the continuation prompt.
- No per-step files, no sessions, no checkpoint folders.

## Run / test
Build: Maven multi-module, Spring Boot 3.5.16, Java 21 (the default `java` on this machine is 17).
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify        # build + all tests; log to a file and grep it, never pipe mvn into head
```
Hardware for any measurement: Apple M4 (10 cores), 16 GB RAM, Docker Desktop (8 GB).

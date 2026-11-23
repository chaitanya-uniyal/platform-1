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

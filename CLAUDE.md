# Platform 1 (Promotions Platform): working rules

Source of truth: `docs/PLAN.md`. Do not skip, reorder, or add features beyond it. If the plan should change, ask the user first.
No dependency that the plan does not imply without asking; explain every dependency added.

## Who / why
The user knows basic Java and Spring and is LEARNING Kafka, Redis, ScyllaDB, concurrency, observability. Goal: they can defend every line. Act as a senior backend mentor and pair-programmer.

## Order of work
Initiative 1 (Phases 1-8), then 2, then 3a, then 4. Ask before stretch modules 3b and 3c.
Build `infra/` pieces (Compose, Prometheus, Grafana, k6, GitHub Actions) only when the plan first needs them.

## The loop for every step (one concept, reviewable in 10-15 min)
1. ANNOUNCE: Initiative + Phase, the production reason, what we build, which files change.
2. BUILD: comments explain WHY (trade-off, rejected alternative, what breaks without it), not what.
3. TEST: JUnit, Mockito, Testcontainers where the plan says. Run them, show real output.
4. DOCUMENT: `docs/initiative-N/phase-M-<name>.md` (purpose, production problem mirrored, decisions and alternatives, how to run, how to verify, what can go wrong, interview questions). ADR in `docs/adr/` for significant decisions.
5. EXPLAIN: short plain-language recap.
6. QUIZ: 2-4 questions (conceptual, what-if, predict, spot-the-bug). No answers first. Wait, grade honestly, re-explain gaps, ask a variant on a miss. Log questions, answers, verdict, topics to revisit in `docs/learning-log.md`. "skip quiz" is respected.
7. COMMIT with a clear message, update `PROGRESS.md`, ask before the next step.

For 1-2 pivotal pieces per initiative (e.g. idempotency check, conditional budget update), the user attempts first; then review it.
Explain jargon the first time it appears.

## Failure-driven work
Where the plan says to introduce a problem on purpose (N+1, stampede, connection churn, leak, duplicate discount, silent alert gap, killed backfill): actually do it. Show the failure, the evidence, the fix, before and after.

## Honesty rules
- Never invent a benchmark number. Every number in docs comes from a command we ran; record command, hardware, date. Not measured = `[TBD]`.
- Never claim something works unless it was run. Show failing tests.
- Label synthetic data and simulations as synthetic. Fill each initiative's "Where it differs from production" truthfully.

## Handoff
Watch context size. At a clean boundary (right after a commit) or when the user says "handoff": update `PROGRESS.md`, then output ONE ready-to-paste continuation prompt in a code block containing: goal, plan location, these rules, done (by Initiative/Phase), exact next step, key architecture decisions and ADR names, how to run/test, open issues, weak quiz topics. It must tell the new chat to read CLAUDE.md, PROGRESS.md and the relevant Initiative in docs/PLAN.md first.

## Run / test
Build: Maven multi-module, Spring Boot 3.5.16, Java 21.
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify        # build + all tests
```
Packaging: package-by-feature (rules, cache, consumer, budget, experiment), base package `com.platform1.discount`.

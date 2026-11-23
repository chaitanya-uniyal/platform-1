# S08 · Initiative 1 › Phase 4 · Idempotent Kafka consumer with retry and DLT

`Session 1 › Initiative 1 › Phase 4 › Step S08 (1 of 1 in phase)` · prev: [← S07](S07-I1-P3-rule-cache-io-budget.md) · next: [S09 →](S09-housekeeping-handoff-progress.md) · phase: [I1-P4](../phases/I1-P4-kafka-write-path.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
`OrderEventListener` (`@RetryableTopic` → `orders.placed.retry` → `orders.placed.dlt`) and `EntitlementEventProcessor`,
which uses one DB transaction: `known_users` check → `processed_events` ON CONFLICT DO NOTHING → version-guarded
upsert → after commit, DEL the cache key. Offsets are committed only after the DB commit (`ack-mode=record`).
Also: `V3__known_users`, a poison-pill parser, and Redis + Kafka in compose.

## Why
Kafka is at-least-once and events can be reordered or arrive before their user. Effects must still apply exactly once.

## Commit
`d709b61` (2026-11-23 22:59) feat(consumer): consume orders.placed idempotently with retry and dead-letter topics. 20 files, +679/−2.

## Files changed
`consumer/*` (8 classes), `entitlement/KnownUsers`, `V3__known_users.sql`, `application.yml`, `pom.xml` (+spring-kafka,
testcontainers kafka), `TestcontainersConfig` (+kafka 3.8.1), `OrderEventParserTest`, `OrderEventFlowIT`, ADR 0006,
ADR 0007, phase-4 doc, `infra/docker-compose.yml`, `PROGRESS.md`

## Tests
Re-run 2026-11-23 ~23:17 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
unit `OrderEventParserTest` 2 → unit total **64/0**; IT `OrderEventFlowIT` 6 → IT total **21, Failures: 0, Errors: 0** (48 s).

## Errors hit
[ERRORS #9-#12](../ERRORS.md): `attemptsExpression` does not exist; Kafka 3.9.0 container fails (0.0.0.0 advertised
listener; pinned 3.8.1, mechanism [UNVERIFIED]); the DLT test consumer used an unset bootstrap property; the DLT header
name was wrong. Dead end: piping `mvn` into `head` truncated the log.

## Decisions
ADR 0006 (`known_users`, a deviation from the plan's tables), ADR 0007 (consumer semantics, image pin).

## Next
[S09](S09-housekeeping-handoff-progress.md).

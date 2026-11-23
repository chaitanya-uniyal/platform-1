# Phase checkpoint · Initiative 1 › Phase 4 · The write path through Kafka

`Session 1 › Initiative 1 › Phase 4 (of 8)` · steps: [S08](../steps/S08-I1-P4-kafka-consumer.md) · prev: [← I1-P3](I1-P3-storage-and-caching.md) · next: [I1-P5 →](I1-P5-budgets-and-redemption.md)
Design doc: [phase-4-kafka-write-path.md](../../initiative-1/phase-4-kafka-write-path.md) · Status: **complete** at `d709b61`

## Summary
`orders.placed` events update entitlements with exactly-once effects despite at-least-once delivery. Failures go
through a non-blocking retry topic to a DLT, with the reason in headers.

## What was built
Listener, parser, transactional processor, the `known_users` registry (V3), topic config, and compose with Redis and Kafka.

## Decisions and alternatives
| Decision | Rejected | ADR |
|---|---|---|
| Offset committed after the DB commit (`ack-mode=record`) | Commit first (loses events on a crash) | 0007 |
| Dedupe row + update in one transaction, plus an SQL version guard | Kafka EOS transactions (do not cover Postgres) | 0007 |
| `@RetryableTopic` single `.retry` + `.dlt` | Blocking retries in the listener (stall the partition, risk rebalances) | 0007 |
| Parse in the listener; invalid → DLT, no retries | Kafka deserializer (a poison pill wedges the partition) | 0007 |
| Evict the cache after commit | Before commit (a reader can re-cache the old row) | 0007 |
| `known_users` table (**deviation**) | Apply anyway; block the partition | 0006 |

## Errors and fixes
[ERRORS #9-#12](../ERRORS.md): `attemptsExpression` → `attempts`; the Kafka 3.9.0 container fails → pinned 3.8.1 (diagnosed with a
standalone probe; the start script and entrypoint were correct; exact mechanism [UNVERIFIED]); the DLT test consumer
bootstrap → `KafkaConnectionDetails`; header `kafka_exception-message`.

## Dead ends
`mvn ... | grep | head -30` filled with Spring's condition report and backgrounded the command; the first diagnosis
read stale failsafe reports. Fixed by logging to a file.

## Failure-driven experiments
Built as tests rather than toggled faults: a duplicate redelivery, an out-of-order pair, an event before its user,
a never-registered user → DLT, a poison pill → DLT. All 6 pass. (Killed-consumer drills come in Initiative 4.)

## Measurements
None. Consumer lag and throughput: [TBD] (Initiative 4 dashboards / Phase 8).

## Test state (full module suite at phase end)
Re-run 2026-11-23 ~23:17 IST at `d709b61`, `mvn -B verify`, Apple Silicon arm64, 16 GB RAM, macOS 27.0.1, Docker Desktop (8 GB), JDK 21.0.8: unit **64/0**, IT **21/0** (incl. `OrderEventFlowIT` 6), BUILD SUCCESS (48 s).

## Where it differs from production
A single broker with RF 1, no schema registry, no real user-service stream, synthetic events.

## Interview questions this phase answers
What if an event is processed twice? · Why commit the offset after the DB commit, and what does it cost? · What if an
event arrives before the user exists? · Why not Kafka EOS? · What is a poison pill? · Why evict after commit?

## Revisit
`processed_events` retention; a DLT replay tool; the Kafka image pin (upgrade Testcontainers later).

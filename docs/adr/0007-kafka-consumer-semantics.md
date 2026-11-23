# ADR 0007: Kafka consumer: at-least-once delivery, exactly-once effects, non-blocking retries

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 4.

- **Key = user ID**: per-user ordering within a partition. Cross-partition order is irrelevant (different users).
- **Offset committed after the DB commit** (`enable-auto-commit=false`, `ack-mode=record`; the container commits after
  the listener returns, and the listener returns after the `@Transactional` processor committed). A crash between the
  two redelivers the event: at-least-once. Cost: duplicates must be tolerated.
- **Exactly-once effects**: `processed_events` insert (ON CONFLICT DO NOTHING) and the entitlement update in **one**
  transaction, plus the `version` guard in SQL. Rejected: Kafka transactions / EOS, which only cover Kafka-to-Kafka
  writes, not an external PostgreSQL.
- **Out-of-order**: snapshot events with a per-user version (ADR 0001); older versions are counted as `stale`.
- **Non-blocking retries** with Spring Kafka `@RetryableTopic`: one `orders.placed.retry` topic with a fixed delay,
  then `orders.placed.dlt`; error message and stack trace in DLT headers. Rejected: blocking retries in the listener
  (stalls the partition and risks `max.poll.interval.ms` rebalances).
- **Non-retryable errors** (`InvalidEventException`: malformed JSON, invariant violations) skip retries and go
  straight to the DLT. Parsing happens in the listener (not a Kafka deserializer) so a poison pill cannot wedge a partition.
- **Cache eviction after commit** via `TransactionSynchronization.afterCommit`; evicting before commit lets a concurrent
  reader re-cache the old row.
- Dependencies: `spring-kafka` (brings `spring-retry` for `@Backoff`), test `org.testcontainers:kafka`.
- **Broker image pinned to `apache/kafka:3.8.1`.** With 3.9.0, the Testcontainers 1.21.4 `KafkaContainer` fails at
  broker start: `advertised.listeners cannot use the nonroutable meta-address 0.0.0.0` (reproduced 2026-11-23 with a
  standalone probe; the generated start script was correct, and 3.8.1 started with the same code). Revisit when
  Testcontainers is upgraded.

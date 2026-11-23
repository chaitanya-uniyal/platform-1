# Initiative 1, Phase 4: The write path through Kafka

## Purpose
Consume `orders.placed` and update entitlements asynchronously, so the read path never calls the order service.

## Production problem it mirrors
Kafka delivers **at least once**: rebalances, crashes and producer retries all cause redelivery. Partitions are
ordered, but a user's events can still arrive "logically" out of order (producer retries, replays). Events can also
outrun the data they depend on (an order for a user whose registration has not been processed yet). A naive
consumer double-applies, regresses state, or drops events.

## Flow
```
orders.placed (key = userId, 3 partitions)
   -> OrderEventListener -> OrderEventParser (bad payload -> InvalidEventException -> DLT, no retries)
   -> EntitlementEventProcessor  [one DB transaction]
        1. known_users check        (unknown -> UserNotYetKnownException -> retry topic)
        2. INSERT processed_events ON CONFLICT DO NOTHING   (0 rows -> DUPLICATE)
        3. Entitlement.apply + upsert WHERE version < new   (older -> STALE)
        4. commit -> afterCommit: DEL Redis key
   <- listener returns -> container commits the offset
failures -> orders.placed.retry (fixed delay, non-blocking) -> ... -> orders.placed.dlt (error in headers)
```

## Design decisions (ADR 0006, ADR 0007)
- Offset after DB commit: at-least-once delivery + idempotent processing = exactly-once *effects*.
- Dedupe row and state change in one transaction. Without that, a crash between them either records "processed"
  without the update (event lost) or applies without recording (double-apply on redelivery).
- Version guard in SQL as well as in Java: two consumers racing (for example, during a rebalance) cannot regress state.
- Non-blocking retry topic, not in-listener sleeps: other users on the partition keep flowing.
- Poison pills: parse in the listener, classify as non-retryable, DLT immediately.
- Evict the cache after commit, not before.

## How to run
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
docker compose -f infra/docker-compose.yml up -d     # postgres, redis, kafka
mvn -B verify
```

## How to verify (run 2026-11-23, Apple Silicon 16 GB, Docker Desktop)
`mvn -B verify`: 64 unit + 21 integration tests, 0 failures. `OrderEventFlowIT` (real Kafka/Postgres/Redis):
- applies an event and the cached "absent" sentinel is evicted, so the reader sees the new state;
- the same event ID sent twice -> one `processed_events` row, `duplicate` counter increments;
- version 2 then version 1 -> final version 2, `stale` counter increments;
- event for an unregistered user -> not applied; after registration it is applied via the retry topic;
- user never registered -> DLT after 3 attempts, `kafka_exception-message` = "Listener failed; user not yet known: ...",
  and no `processed_events` row (the failed transaction rolled back);
- malformed JSON -> DLT directly with "invalid orders.placed payload".

Problems hit and fixed while building, recorded honestly:
1. `apache/kafka:3.9.0` would not start under Testcontainers 1.21.4 (`advertised.listeners cannot use ... 0.0.0.0`).
   Diagnosed with a standalone probe (start script correct, entrypoint correct); 3.8.1 starts. Pinned (ADR 0007).
2. The DLT test consumer read `spring.kafka.bootstrap-servers`, which `@ServiceConnection` does not set, so it polled
   a non-existent broker. Fixed by using `KafkaConnectionDetails`.
3. The DLT header name is `kafka_exception-message` in this Spring Kafka version, not `kafka_dlt-exception-message`.

## What can go wrong
- `processed_events` grows forever. Production needs a retention job (delete rows older than the topic retention,
  since an event older than that cannot be redelivered). Not built; noted as a follow-up.
- A long DB outage pushes everything to the DLT after 3 attempts; the DLT needs a replay tool (operational follow-up).
- Cache eviction failure: Redis stale until TTL (bounded, counted as `entitlement.cache{result=error}`).
- Consumer lag: exposed by Kafka client metrics through Micrometer; dashboards and alerts come in Initiative 4.

## Where it differs from production
Single broker, replication factor 1, no schema registry (JSON with a validated record instead of Avro/Protobuf), no
real user-service stream (registration is done by tests). Events are synthetic.

## Interview questions
- What happens if a Kafka event is processed twice? (Dedupe row + version guard; counted as duplicate.)
- Why commit the offset after the database commit, and what does that cost you? (No loss; duplicates must be tolerated.)
- What happens if an event arrives before the user exists? (Retry topic with delay, then DLT with the reason.)
- Why not Kafka exactly-once transactions here?
- What is a poison pill and how do you stop it blocking a partition?
- Why evict the cache after commit rather than before?

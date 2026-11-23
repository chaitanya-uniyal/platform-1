package com.platform1.discount.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.KnownUsers;
import com.platform1.discount.entitlement.OrderStateChange;
import com.platform1.discount.entitlement.OrderStatus;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;

/** End to end against real Kafka, PostgreSQL and Redis. Retry delay is shortened for test speed. */
@SpringBootTest(properties = {"events.orders-placed.retry-delay-ms=500", "events.orders-placed.max-attempts=3"})
@Import(TestcontainersConfig.class)
class OrderEventFlowIT {

    private static final Duration WAIT = Duration.ofSeconds(40);

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ObjectMapper json;
    @Autowired KnownUsers knownUsers;
    @Autowired EntitlementRepository repo;
    @Autowired EntitlementReader reader; // caching reader
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry metrics;
    // From the service connection, not the property: @ServiceConnection does not set spring.kafka.bootstrap-servers.
    @Autowired KafkaConnectionDetails kafkaConnection;

    private static String uid() {
        return "u-" + UUID.randomUUID();
    }

    private void send(String userId, String eventId, OrderStatus status, int count, long version) throws Exception {
        var change = new OrderStateChange(eventId, userId, "o-" + version, status, count, version, Instant.now());
        kafka.send("orders.placed", userId, json.writeValueAsString(change)).get();
    }

    private long processedCount(String eventId) {
        return jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :e").param("e", eventId)
                .query(Long.class).single();
    }

    private double counter(String result) {
        return metrics.counter("entitlement.events", "result", result).count();
    }

    @Test
    void appliesTheEventAndEvictsTheStaleCacheEntry() throws Exception {
        String u = uid();
        knownUsers.register(u);
        assertThat(reader.find(u)).isEmpty();               // caches the "absent" sentinel

        send(u, "e-" + u, OrderStatus.PLACED, 1, 1);

        await().atMost(WAIT).untilAsserted(() ->
                assertThat(reader.find(u)).map(Entitlement::firstOrderEligible).contains(false));
        assertThat(repo.find(u).orElseThrow().version()).isEqualTo(1);
    }

    @Test
    void redeliveredEventIsAppliedOnce() throws Exception {
        String u = uid();
        knownUsers.register(u);
        double before = counter("duplicate");

        send(u, "dup-" + u, OrderStatus.PLACED, 1, 1);
        send(u, "dup-" + u, OrderStatus.PLACED, 1, 1);      // same event ID: a redelivery

        await().atMost(WAIT).untilAsserted(() -> assertThat(counter("duplicate")).isGreaterThan(before));
        assertThat(processedCount("dup-" + u)).isEqualTo(1);
        assertThat(repo.find(u).orElseThrow().version()).isEqualTo(1);
    }

    @Test
    void olderEventArrivingLateDoesNotOverwriteNewerState() throws Exception {
        String u = uid();
        knownUsers.register(u);
        double before = counter("stale");

        send(u, "v2-" + u, OrderStatus.CANCELLED, 0, 2);    // newer state arrives first
        send(u, "v1-" + u, OrderStatus.PLACED, 1, 1);       // older one arrives late

        await().atMost(WAIT).untilAsserted(() -> assertThat(counter("stale")).isGreaterThan(before));
        Entitlement e = repo.find(u).orElseThrow();
        assertThat(e.version()).isEqualTo(2);
        assertThat(e.firstOrderEligible()).isTrue();
    }

    @Test
    void eventBeforeTheUserExistsIsParkedThenAppliedOnceTheUserIsRegistered() throws Exception {
        String u = uid();
        send(u, "early-" + u, OrderStatus.PLACED, 1, 1);    // user not registered yet

        Thread.sleep(300);
        assertThat(repo.find(u)).isEmpty();                 // parked, not applied, not lost
        knownUsers.register(u);                             // registration catches up

        await().atMost(WAIT).untilAsserted(() -> assertThat(repo.find(u)).isPresent());
        assertThat(repo.find(u).orElseThrow().firstOrderEligible()).isFalse();
    }

    @Test
    void eventForAnUserWhoNeverAppearsEndsInTheDeadLetterTopicWithTheErrorRecorded() throws Exception {
        String u = uid();
        send(u, "lost-" + u, OrderStatus.PLACED, 1, 1);

        ConsumerRecord<String, String> dead = awaitDeadLetter(u);

        assertThat(headerText(dead, "kafka_exception-message")).contains("user not yet known");
        assertThat(processedCount("lost-" + u)).isZero();   // the failed transaction recorded nothing
        assertThat(repo.find(u)).isEmpty();
    }

    @Test
    void malformedPayloadGoesStraightToTheDeadLetterTopic() throws Exception {
        String key = "poison-" + uid();
        kafka.send("orders.placed", key, "{this is not json").get();

        ConsumerRecord<String, String> dead = awaitDeadLetter(key);

        assertThat(headerText(dead, "kafka_exception-message")).contains("invalid orders.placed payload");
    }

    // ---- helpers ----

    private ConsumerRecord<String, String> awaitDeadLetter(String key) {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, String.join(",", kafkaConnection.getBootstrapServers()));
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "test-dlt-" + UUID.randomUUID());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            consumer.subscribe(List.of("orders.placed.dlt"));
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        return r;
                    }
                }
            }
        }
        throw new AssertionError("no dead-letter record for key " + key);
    }

    private static String headerText(ConsumerRecord<String, String> r, String name) {
        var h = r.headers().lastHeader(name);
        if (h == null) {
            var names = new java.util.ArrayList<String>();
            r.headers().forEach(x -> names.add(x.key()));
            throw new AssertionError("header " + name + " missing; present: " + names);
        }
        return new String(h.value());
    }
}

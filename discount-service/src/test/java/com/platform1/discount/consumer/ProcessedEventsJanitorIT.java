package com.platform1.discount.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfig.class)
class ProcessedEventsJanitorIT {

    static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;

    ProcessedEventsJanitor janitor(SimpleMeterRegistry metrics) {
        EventsProperties props = new EventsProperties("orders.placed", 3, 4, 5000, Duration.ofDays(7), Duration.ofDays(8),
                Duration.ofHours(1), 10);
        return new ProcessedEventsJanitor(jdbc, props, Clock.fixed(NOW, ZoneOffset.UTC), metrics);
    }

    void insert(String prefix, int n, Duration age) {
        for (int i = 0; i < n; i++) {
            jdbc.sql("INSERT INTO processed_events (event_id, processed_at) VALUES (:id, :at)")
                    .param("id", prefix + i).param("at", java.sql.Timestamp.from(NOW.minus(age))).update();
        }
    }

    long count(String prefix) {
        return jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id LIKE :p").param("p", prefix + "%")
                .query(Long.class).single();
    }

    @Test
    void deletesOnlyIdsOlderThanTheDedupeRetentionInBatches() {
        insert("jan-old-", 25, Duration.ofDays(9));
        insert("jan-edge-", 3, Duration.ofDays(8).minusMinutes(1));     // just inside the window: kept
        insert("jan-new-", 5, Duration.ofMinutes(1));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();

        long purged = janitor(metrics).purgeOnce();

        assertThat(count("jan-old-")).isZero();
        assertThat(count("jan-edge-")).isEqualTo(3);
        assertThat(count("jan-new-")).isEqualTo(5);
        assertThat(purged).isGreaterThanOrEqualTo(25);                    // 3 batches of 10 (other tests' old rows too)
        assertThat(metrics.counter("entitlement.dedupe.purged").count()).isEqualTo(purged);
    }

    @Test
    void theJanitorRunsOnItsOwnScheduleAndStops() throws Exception {
        EventsProperties props = new EventsProperties("orders.placed", 3, 4, 5000, Duration.ofDays(7), Duration.ofDays(8),
                Duration.ofMillis(200), 10);
        ProcessedEventsJanitor scheduled = new ProcessedEventsJanitor(jdbc, props, Clock.fixed(NOW, ZoneOffset.UTC),
                new SimpleMeterRegistry());
        insert("jan-sched-", 3, Duration.ofDays(20));
        scheduled.start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (count("jan-sched-") > 0 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(count("jan-sched-")).isZero();
            assertThat(scheduled.isRunning()).isTrue();
        } finally {
            scheduled.stop();
        }
        assertThat(scheduled.isRunning()).isFalse();
    }

    @Test
    void onlyTheInstanceHoldingTheLockPurges() throws Exception {
        insert("jan-lock-", 4, Duration.ofDays(30));
        try (Connection other = dataSource.getConnection(); Statement s = other.createStatement()) {
            other.setAutoCommit(false);
            s.execute("SELECT pg_advisory_xact_lock(" + ProcessedEventsJanitor.LOCK_KEY + ")");   // another instance

            assertThat(janitor(new SimpleMeterRegistry()).purgeOnce()).isZero();
            assertThat(count("jan-lock-")).isEqualTo(4);
            other.rollback();
        }
        assertThat(janitor(new SimpleMeterRegistry()).purgeOnce()).isGreaterThanOrEqualTo(4);
        assertThat(count("jan-lock-")).isZero();
    }
}

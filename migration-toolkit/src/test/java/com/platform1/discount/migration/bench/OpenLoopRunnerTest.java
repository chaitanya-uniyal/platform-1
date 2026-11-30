package com.platform1.discount.migration.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class OpenLoopRunnerTest {

    static final SyntheticPopulation POP = new SyntheticPopulation(
            new PopulationParameters(1_000, 1.0, 4.0, 0.1, 730, 1, Instant.parse("2026-11-30T00:00:00Z")));
    static final ZipfKeys KEYS = new ZipfKeys(POP);

    /** A fake store that takes {@code serviceMillis} per call and counts what it was asked. */
    static class FakeStore implements StoreClient {
        final long serviceMillis;
        final boolean failWrites;
        final AtomicLong reads = new AtomicLong();
        final AtomicLong writes = new AtomicLong();
        volatile long lastVersion;

        FakeStore(long serviceMillis, boolean failWrites) {
            this.serviceMillis = serviceMillis;
            this.failWrites = failWrites;
        }

        @Override
        public boolean read(String userId) {
            sleep();
            reads.incrementAndGet();
            return true;
        }

        @Override
        public void write(EntitlementRow row) {
            sleep();
            if (failWrites) {
                throw new IllegalStateException("store down");
            }
            writes.incrementAndGet();
            lastVersion = row.version();
        }

        private void sleep() {
            if (serviceMillis > 0) {
                try {
                    Thread.sleep(serviceMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public void close() {
        }
    }

    @Test
    void aFastStoreGetsTheTargetRateAndTheReadShare() {
        FakeStore store = new FakeStore(0, false);
        OpenLoopRunner.Result r = new OpenLoopRunner().run(store, POP, KEYS,
                new OpenLoopRunner.Settings(2_000, Duration.ofMillis(200), Duration.ofSeconds(1), 0.9, 8, 1));

        assertThat(r.achievedRate()).isCloseTo(2_000, within(100.0));
        assertThat(r.saturated()).isFalse();
        assertThat(r.errors()).isZero();
        double readShare = (double) r.reads().count() / (r.reads().count() + r.writes().count());
        assertThat(readShare).isCloseTo(0.9, within(0.03));
        assertThat(store.lastVersion).isGreaterThan(1_000_000L);   // versions are newer than anything seeded
        assertThat(r.line()).startsWith("RESULT store=fake target=2000/s");
    }

    @Test
    void aSlowStoreShowsUpAsQueueingLatencyNotAsAQuieterClient() {
        // 1 worker, 5 ms per call: capacity 200/s against 1,000/s offered. A closed-model client would just slow
        // down and report ~5 ms; measured from the SCHEDULED start, the waiting is counted.
        OpenLoopRunner.Result r = new OpenLoopRunner().run(new FakeStore(5, false), POP, KEYS,
                new OpenLoopRunner.Settings(1_000, Duration.ZERO, Duration.ofMillis(500), 1.0, 1, 1));

        assertThat(r.saturated()).isTrue();
        assertThat(r.reads().p99()).isGreaterThan(50_000);     // > 50 ms: queueing, far above the 5 ms service time
        assertThat(r.maxBacklog()).isGreaterThan(100);
    }

    @Test
    void queueingDuringTheWarmupDoesNotCountAsSaturation() {
        // Slow (20 ms per call) for the first 300 ms, like a pool still opening connections, then instant.
        long slowUntil = System.nanoTime() + 300_000_000L;
        StoreClient slowStart = new FakeStore(0, false) {
            @Override
            public boolean read(String userId) {
                if (System.nanoTime() < slowUntil) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return true;
            }
        };
        OpenLoopRunner.Result r = new OpenLoopRunner().run(slowStart, POP, KEYS,
                new OpenLoopRunner.Settings(1_000, Duration.ofMillis(800), Duration.ofMillis(500), 1.0, 2, 1));

        assertThat(r.saturated()).as(r.line()).isFalse();
        assertThat(r.maxBacklog()).isLessThan(100);
    }

    @Test
    void errorsAreCountedWithTheFirstMessage() {
        OpenLoopRunner.Result r = new OpenLoopRunner().run(new FakeStore(0, true), POP, KEYS,
                new OpenLoopRunner.Settings(1_000, Duration.ZERO, Duration.ofMillis(300), 0.0, 4, 1));

        assertThat(r.errors()).isGreaterThan(200);
        assertThat(r.firstError()).isEqualTo("IllegalStateException: store down");
        assertThat(r.line()).contains("firstError=\"IllegalStateException: store down\"");
    }

    @Test
    void settingsAreValidated() {
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(0, Duration.ZERO, Duration.ofSeconds(1), 0.5, 1, 1))
                .hasMessageContaining("rate=0");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ofSeconds(1), 1.5, 1, 1))
                .hasMessageContaining("readShare");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ZERO, 0.5, 1, 1))
                .hasMessageContaining("duration");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ofSeconds(-1), 0.5, 1, 1))
                .hasMessageContaining("duration");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ofSeconds(-1), Duration.ofSeconds(1), 0.5, 1, 1))
                .hasMessageContaining("warmup");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ofSeconds(1), 0.5, 0, 1))
                .hasMessageContaining("workers=0");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ofSeconds(1), -0.1, 1, 1))
                .hasMessageContaining("readShare");
        assertThatThrownBy(() -> new OpenLoopRunner.Settings(10, Duration.ZERO, Duration.ofSeconds(1), Double.NaN, 1, 1))
                .hasMessageContaining("readShare");
    }

    @Test
    void zipfKeysFollowTheModelsWeights() {
        int draws = 1_000_000;
        long[] counts = new long[POP.size() + 1];
        java.util.SplittableRandom random = new java.util.SplittableRandom(7);
        for (int i = 0; i < draws; i++) {
            counts[KEYS.rank(random.nextDouble())]++;
        }
        for (int rank : new int[] {1, 2, 10, 100}) {
            double expected = POP.weight(rank) * draws;
            // within 5 standard deviations of a binomial count
            assertThat((double) counts[rank]).as("rank %d", rank).isCloseTo(expected, within(5 * Math.sqrt(expected) + 1));
        }
        assertThat(KEYS.rank(0.0)).isEqualTo(1);
        assertThat(KEYS.rank(Math.nextDown(1.0))).isBetween(1, POP.size());
    }

    @Test
    void benchPropertiesRejectUnknownStoresAndBadContactPoints() {
        assertThatThrownBy(() -> props("mysql", "localhost:9042")).hasMessageContaining("bench.store");
        assertThatThrownBy(() -> props("scylla", "localhost").contactPoint()).hasMessageContaining("host:port");
        assertThat(props("cassandra", "localhost:9043").contactPoint().getPort()).isEqualTo(9043);
    }

    static BenchProperties props(String store, String contact) {
        return new BenchProperties(store, 100, Duration.ZERO, Duration.ofSeconds(1), 0.95, 4, 1, contact,
                "datacenter1", "discount", 16);
    }
}

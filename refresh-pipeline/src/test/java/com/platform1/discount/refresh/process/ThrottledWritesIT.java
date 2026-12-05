package com.platform1.discount.refresh.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.throttle.ThrottleProperties;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** The write throttle in a real range (Phase 6): what it is asked for, what it is told, and what a wait holds. */
class ThrottledWritesIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 31L);
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private final DataSource dataSource = TestDatabase.dataSource();

    /** Records every call, and checks during each wait that no connection of the processor holds a transaction id. */
    private final class Recording implements WriteThrottle {
        final List<Integer> acquired = new ArrayList<>();
        final List<Integer> recorded = new ArrayList<>();
        final List<Long> writersDuringWait = new ArrayList<>();

        @Override
        public long acquire(int rows) {
            acquired.add(rows);
            try {
                // A backend gets a transaction id when it writes or locks a row (a lease renewal, the strategy row
                // FOR SHARE, an upsert). None may have one while a worker waits, or the wait would hold those locks.
                writersDuringWait.add(TestPopulation.count(dataSource, "SELECT count(*) FROM pg_stat_activity "
                        + "WHERE datname = current_database() AND pid <> pg_backend_pid() AND backend_xid IS NOT NULL"));
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            return 0;
        }

        @Override
        public void record(int rows, long writeNanos) {
            assertThat(writeNanos).isPositive();
            recorded.add(rows);
        }
    }

    @Test
    void theThrottleIsAskedForEveryRowWrittenAndAWaitHoldsNoTransaction() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, false);   // every row is an insert: 20 batches of 100
        Recording throttle = new Recording();

        RangeResult r = processor(throttle, 9).process(null, null);

        assertThat(r.written()).isEqualTo(2_000);
        assertThat(throttle.acquired).hasSize(20).allMatch(n -> n == 100);
        assertThat(throttle.recorded).isEqualTo(throttle.acquired);
        assertThat(throttle.writersDuringWait).hasSize(20).allMatch(n -> n == 0);
    }

    @Test
    void onlyTheRowsThatChangeAreAskedFor() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, true);    // rows already equal the history
        TestPopulation.execute(dataSource, "UPDATE entitlements SET repeat_tier = CASE repeat_tier WHEN 'GOLD' THEN "
                + "'NONE' ELSE 'GOLD' END WHERE user_id IN ('" + POPULATION.user(5).userId() + "', '"
                + POPULATION.user(6).userId() + "', '" + POPULATION.user(1_500).userId() + "')");
        Recording throttle = new Recording();

        RangeResult r = processor(throttle, 9).process(null, null);

        assertThat(r.written()).isEqualTo(3);
        assertThat(throttle.acquired.stream().mapToInt(Integer::intValue).sum()).isEqualTo(3);   // batches with nothing
        assertThat(throttle.recorded.stream().mapToInt(Integer::intValue).sum()).isEqualTo(3);   // to write ask nothing
    }

    /** Real time: 2,000 rows at a fixed 4,000 rows/s from an empty bucket take at least half a second. */
    @Test
    void aFixedRateHoldsTheRangeToThatRate() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, false);
        AdaptiveThrottle throttle = new AdaptiveThrottle(
                new ThrottleProperties(4_000, 4_000, false, 200, 0.5, 1_000, Duration.ofSeconds(1), 500, 1));

        long t0 = System.nanoTime();
        RangeResult r = processor(throttle, 9).process(null, null);
        long elapsed = System.nanoTime() - t0;

        assertThat(r.written()).isEqualTo(2_000);
        assertThat(elapsed).isGreaterThanOrEqualTo(450_000_000L);
        assertThat(r.throttleNanos()).isPositive().isLessThanOrEqualTo(r.writeNanos());
        assertThat(throttle.summary().waitedNanos()).isEqualTo(r.throttleNanos());
    }

    private RangeProcessor processor(WriteThrottle throttle, long cycleId) {
        return new RangeProcessor(dataSource, new ProcessProperties(100, 500), Clock.fixed(NOW, ZoneOffset.UTC), cycleId,
                throttle);
    }
}

package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.calibrate.LeastSquares;
import com.platform1.discount.refresh.plan.CostModel;
import com.platform1.discount.refresh.plan.CostModelStore;
import com.platform1.discount.refresh.plan.PlanStore;
import com.platform1.discount.refresh.plan.PlanStrategy;
import com.platform1.discount.refresh.plan.ShardPlanner;
import com.platform1.discount.refresh.plan.UserCostReader;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.process.RangeProcessor;
import com.platform1.discount.refresh.process.RangeWork;
import com.platform1.discount.refresh.process.WriteThrottle;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 7: failures in the middle of a cycle leave NO GAPS and NO DUPLICATES. Every user's stored tier is first made
 * wrong, so the cycle must write all 2,000 rows; a test-only trigger records every COMMITTED row write of
 * entitlements, so "each row written exactly once" is checked directly, not inferred.
 */
class FailureIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 41L);
    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
    private static final ProcessProperties BATCHES_OF_100 = new ProcessProperties(100, 500);

    private final DataSource dataSource = TestDatabase.dataSource();
    private CostModel model;

    @BeforeEach
    void everyRowWrong() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, true);
        TestPopulation.execute(dataSource, "UPDATE entitlements SET repeat_tier = CASE repeat_tier WHEN 'NONE' THEN 'GOLD' "
                + "WHEN 'GOLD' THEN 'NONE' WHEN 'BRONZE' THEN 'SILVER' ELSE 'BRONZE' END");
        model = new CostModelStore(dataSource).save(new LeastSquares.Fit(0, 20, 1, 1), 3, 10, 10);
        // Installed after the setup writes: it sees the cycle's writes only.
        TestPopulation.execute(dataSource, """
                CREATE TABLE test_write_audit (user_id text NOT NULL, cycle_id bigint, op text NOT NULL);
                CREATE FUNCTION test_write_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO test_write_audit VALUES (NEW.user_id, NEW.refresh_cycle_id, TG_OP); RETURN NULL; END $$;
                CREATE TRIGGER test_write_audit AFTER INSERT OR UPDATE ON entitlements
                    FOR EACH ROW EXECUTE FUNCTION test_write_audit();""");
    }

    @AfterEach
    void dropTheAudit() throws SQLException {   // the container is shared with every other test class
        TestPopulation.execute(dataSource, "DROP TRIGGER IF EXISTS test_write_audit ON entitlements; "
                + "DROP FUNCTION IF EXISTS test_write_audit(); DROP TABLE IF EXISTS test_write_audit");
    }

    /**
     * Two workers on ONE shard at the same time: A works slowly (each batch waits 30 ms in its throttle, outside any
     * transaction); after A's third batch its lease is expired on purpose while A keeps going; B claims the shard
     * (epoch 2) from A's checkpoint and runs it at full speed alongside A. A's next lease check fails and its batch
     * rolls back; B completes the shard.
     */
    @Test
    void twoWorkersRunningOneShardAtOnceWriteEveryRowExactlyOnce() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(10));
        assertThat(leases.start(cycle)).isTrue();
        CountDownLatch aWroteThreeBatches = new CountDownLatch(3);
        WriteThrottle slow = new WriteThrottle() {
            @Override
            public long acquire(int rows) {
                aWroteThreeBatches.countDown();
                sleep(30);
                return 30_000_000L;
            }

            @Override
            public void record(int rows, long writeNanos) {
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Worker.Report> a = pool.submit(new Worker("A", cycle, leases, processor(cycle, slow), Duration.ofMillis(20), 3));
        assertThat(aWroteThreeBatches.await(30, TimeUnit.SECONDS)).isTrue();

        long expired = TestPopulation.count(dataSource, "WITH x AS (UPDATE refresh.shards SET lease_expires_at = "
                + "clock_timestamp() WHERE cycle_id = " + cycle + " AND lease_owner = 'A' RETURNING 1) SELECT count(*) FROM x");
        Future<Worker.Report> b = pool.submit(new Worker("B", cycle, leases, processor(cycle, WriteThrottle.NONE),
                Duration.ofMillis(20), 3));
        Worker.Report ra = a.get(60, TimeUnit.SECONDS);
        Worker.Report rb = b.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(expired).isEqualTo(1);
        assertThat(ra.leasesLost()).isEqualTo(1);
        assertThat(ra.completed()).isZero();
        assertThat(rb.completed()).isEqualTo(1);
        assertThat(TestPopulation.count(dataSource, "SELECT lease_epoch FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND completed_by = 'B'")).isEqualTo(2);
        assertNoGapsNoDuplicates(cycle, leases);
    }

    /**
     * Lease chaos: 4 workers, 10 shards, a 200 ms lease, and before every batch a random pause of 0-300 ms (outside
     * any transaction, where Phase 6's throttle waits). About a third of the gaps between renewals outlast the lease:
     * shards change hands again and again, each time from the last committed checkpoint.
     */
    @Test
    void underConstantLeaseExpiryEveryRowIsWrittenExactlyOnce() throws Exception {
        long cycle = plan(10);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(200));
        assertThat(leases.start(cycle)).isTrue();
        Random random = new Random(7);
        WriteThrottle chaos = new WriteThrottle() {
            @Override
            public long acquire(int rows) {
                int pause;
                synchronized (random) {
                    pause = random.nextInt(300);
                }
                sleep(pause);
                return pause * 1_000_000L;
            }

            @Override
            public void record(int rows, long writeNanos) {
            }
        };
        RangeProcessor processor = processor(cycle, chaos);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Worker.Report>> futures = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            futures.add(pool.submit(new Worker("w" + i, cycle, leases, processor, Duration.ofMillis(20), 3)));
        }
        int lost = 0;
        int completed = 0;
        for (Future<Worker.Report> f : futures) {
            Worker.Report r = f.get(120, TimeUnit.SECONDS);
            lost += r.leasesLost();
            completed += r.completed();
            assertThat(r.stoppedBy()).isEqualTo("all shards completed");
        }
        pool.shutdown();

        assertThat(completed).isEqualTo(10);
        assertThat(lost).as("the chaos really took leases away").isGreaterThan(5);
        assertThat(TestPopulation.count(dataSource, "SELECT max(lease_epoch) FROM refresh.shards WHERE cycle_id = "
                + cycle)).isGreaterThan(1);
        assertNoGapsNoDuplicates(cycle, leases);
    }

    /**
     * The hole the live experiment found: a worker frozen INSIDE its write batch (after the lease renewal, before the
     * commit) keeps the shard row locked. Its lease (1 s) expires, but a claim skips locked rows, so for as long as the
     * session lives nobody can take the shard over.
     */
    @Test
    void withoutTheIdleTimeoutAWorkerFrozenInsideItsBatchHoldsItsShardPastItsLease() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(1));
        assertThat(leases.start(cycle)).isTrue();
        CountDownLatch frozen = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<Worker.Report> a = pool.submit(new Worker("A", cycle, leases, freezesInsideBatch2(dataSource, cycle, frozen,
                2_500), Duration.ofMillis(20), 3));
        assertThat(frozen.await(30, TimeUnit.SECONDS)).isTrue();

        long until = System.nanoTime() + 2_000_000_000L;
        boolean claimed = false;
        while (System.nanoTime() < until && !claimed) {
            claimed = leases.claim(cycle, "B").isPresent();   // the lease expires after 1 s; the row stays locked
            sleep(100);
        }
        assertThat(claimed).isFalse();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND lease_owner = 'A' AND lease_expires_at < clock_timestamp()")).isEqualTo(1);
        a.get(60, TimeUnit.SECONDS);   // A wakes, commits its batch (nobody else could write), and finishes
        pool.shutdown();
        assertNoGapsNoDuplicates(cycle, leases);
    }

    /**
     * The fix (the work command's sessions carry idle_in_transaction_session_timeout = the lease ttl,
     * {@link SessionTimeoutDataSource}): the server ends
     * the frozen session after 1 s idle, rolling its batch back and releasing the row; B takes the shard over from A's
     * checkpoint and completes it. When A wakes, its connection is gone; its lease is gone too, so that error counts as
     * a lost lease (A goes on), not as a failure of the shard.
     */
    @Test
    void withTheIdleTimeoutTheFrozenWorkersShardIsTakenOverAndTheOutputIsExact() throws Exception {
        long cycle = plan(1);
        DataSource withTimeout = new SessionTimeoutDataSource(TestDatabase.dataSource(), Duration.ofSeconds(1));
        assertThat(TestPopulation.count(withTimeout, "SELECT setting::bigint FROM pg_settings "
                + "WHERE name = 'idle_in_transaction_session_timeout'")).isEqualTo(1_000);
        LeaseStore leases = new LeaseStore(withTimeout, Duration.ofSeconds(1));
        assertThat(leases.start(cycle)).isTrue();
        CountDownLatch frozen = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Worker.Report> a = pool.submit(new Worker("A", cycle, leases, freezesInsideBatch2(withTimeout, cycle,
                frozen, 2_500), Duration.ofMillis(20), 3));
        assertThat(frozen.await(30, TimeUnit.SECONDS)).isTrue();
        long t0 = System.nanoTime();
        Future<Worker.Report> b = pool.submit(new Worker("B", cycle, leases, processor(withTimeout, cycle,
                WriteThrottle.NONE), Duration.ofMillis(20), 3));

        Worker.Report rb = b.get(60, TimeUnit.SECONDS);
        long tookOverWithin = System.nanoTime() - t0;
        Worker.Report ra = a.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(rb.completed()).isEqualTo(1);
        assertThat(tookOverWithin).as("B finished the shard while A was still frozen").isLessThan(2_500_000_000L);
        assertThat(ra.completed()).isZero();
        assertThat(ra.leasesLost()).isEqualTo(1);
        assertThat(ra.stoppedBy()).isEqualTo("all shards completed");   // went on, did not stop as failed
        assertThat(TestPopulation.count(dataSource, "SELECT failures FROM refresh.shards WHERE cycle_id = " + cycle))
                .isZero();
        assertNoGapsNoDuplicates(cycle, leases);
    }

    /** A's processor: in its 2nd batch, after the lease renewal (the shard row now locked), it freezes for a while. */
    private RangeWork freezesInsideBatch2(DataSource ds, long cycle, CountDownLatch frozen, long millis) {
        RangeProcessor inner = processor(ds, cycle, WriteThrottle.NONE);
        AtomicInteger batches = new AtomicInteger();
        return (start, resume, end, guard) -> inner.process(start, resume, end, (c, lastKey) -> {
            guard.check(c, lastKey);
            if (batches.incrementAndGet() == 2) {
                frozen.countDown();
                sleep(millis);
            }
        });
    }

    /** Every user's row equals the history, every one was written by this cycle, and none was written twice. */
    private void assertNoGapsNoDuplicates(long cycle, LeaseStore leases) throws SQLException {
        assertThat(leases.finish(cycle)).isTrue();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM test_write_audit")).isEqualTo(2_000);
        assertThat(TestPopulation.count(dataSource, "SELECT count(DISTINCT user_id) FROM test_write_audit WHERE cycle_id = "
                + cycle)).isEqualTo(2_000);
        List<String> wrong = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT user_id, first_order_eligible, repeat_tier, version, refresh_cycle_id FROM entitlements")) {
            Map<String, String> stored = new HashMap<>();
            while (rs.next()) {
                stored.put(rs.getString(1), rs.getBoolean(2) + "," + rs.getString(3) + "," + rs.getLong(4) + ","
                        + rs.getLong(5));
            }
            for (SyntheticUser u : POPULATION) {
                String want = u.firstOrderEligible() + "," + u.repeatTier() + "," + u.version() + "," + cycle;
                if (!want.equals(stored.get(u.userId()))) {
                    wrong.add(u.userId() + ": " + stored.get(u.userId()) + " != " + want);
                }
            }
        }
        assertThat(wrong).isEmpty();
    }

    private RangeProcessor processor(long cycle, WriteThrottle throttle) {
        return processor(dataSource, cycle, throttle);
    }

    private static RangeProcessor processor(DataSource ds, long cycle, WriteThrottle throttle) {
        return new RangeProcessor(ds, BATCHES_OF_100, Clock.fixed(NOW, ZoneOffset.UTC), cycle, throttle);
    }

    private long plan(int shards) {
        UserCostReader reader = new UserCostReader(dataSource);
        UserCostReader.Totals totals = reader.totals();
        double target = ShardPlanner.targetFor(PlanStrategy.EQUAL_USERS, model, totals.users(), totals.orders(), shards);
        var specs = reader.withUsers(it -> ShardPlanner.plan(it, model, PlanStrategy.EQUAL_USERS, target));
        assertThat(specs).hasSize(shards);
        return new PlanStore(dataSource).save(PlanStrategy.EQUAL_USERS, target, model, totals, specs);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

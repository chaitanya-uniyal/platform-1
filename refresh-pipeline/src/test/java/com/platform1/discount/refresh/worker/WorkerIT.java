package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.seed.SyntheticPopulation;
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
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

class WorkerIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 13L);
    private static final Instant A_TIME = Instant.parse("2026-12-05T01:00:00Z");
    private static final Instant B_TIME = Instant.parse("2026-12-05T02:00:00Z");
    private static final ProcessProperties BATCHES_OF_100 = new ProcessProperties(100, 500);

    private final DataSource dataSource = TestDatabase.dataSource();
    private CostModel model;

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, false);   // every write is an insert
        model = new CostModelStore(dataSource).save(new LeastSquares.Fit(0, 20, 1, 1), 3, 10, 10);
    }

    @Test
    void fourWorkersCompleteEveryShardOnceAndWriteEveryUser() throws Exception {
        long cycle = plan(20);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        RecordedEvents events = new RecordedEvents();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Worker.Report>> futures = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            futures.add(pool.submit(new Worker("w" + i, cycle, leases, processor, Duration.ofMillis(50), 3, events)));
        }
        List<Worker.Report> reports = new ArrayList<>();
        for (Future<Worker.Report> f : futures) {
            reports.add(f.get());
        }
        pool.shutdown();

        assertThat(reports.stream().mapToInt(Worker.Report::completed).sum()).isEqualTo(20);
        assertThat(reports.stream().mapToLong(Worker.Report::users).sum()).isEqualTo(2_000);
        assertThat(reports).allMatch(r -> r.leasesLost() == 0 && r.stoppedBy().equals("all shards completed"));
        assertThat(leases.finish(cycle)).isTrue();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND (attempts <> 1 OR completed_at IS NULL OR measured_users <> users)")).isZero();
        assertThat(writtenAt(B_TIME)).isEqualTo(2_000);
        assertThat(events.completed).hasSize(20);                      // the metrics see every completed shard once
        assertThat(events.completed.stream().mapToLong(RangeResult::users).sum()).isEqualTo(2_000);
        assertThat(events.lost).hasValue(0);
    }

    /**
     * Slow but not dead: worker A stalls before its second batch for longer than its lease. Worker B takes the shard
     * over and completes it from A's checkpoint. When A wakes, its batch finds the lease gone and rolls back: only what
     * A committed while it held the lease (its first batch) remains.
     */
    @Test
    void aWorkerTooSlowForItsLeaseIsFencedOutAndTheTakeoverRedoesTheShard() throws Exception {
        long cycle = plan(1);
        LeaseStore oneSecond = new LeaseStore(dataSource, Duration.ofSeconds(1));
        assertThat(oneSecond.start(cycle)).isTrue();
        RangeProcessor aProcessor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(A_TIME, ZoneOffset.UTC), cycle);
        RangeProcessor bProcessor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        Worker.Report[] b = new Worker.Report[1];
        AtomicInteger aBatches = new AtomicInteger();

        RangeWork slowA = (start, resume, end, guard) -> aProcessor.process(start, resume, end, (c, lastKey) -> {
            if (aBatches.incrementAndGet() == 2) {
                try {
                    Thread.sleep(1_500);                               // A stalls: its lease expires
                    b[0] = new Worker("B", cycle, oneSecond, bProcessor, Duration.ofMillis(50), 3).call();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            guard.check(c, lastKey);                                   // the lease check of A's 2nd batch
        });
        RecordedEvents aEvents = new RecordedEvents();
        Worker.Report a = new Worker("A", cycle, oneSecond, slowA, Duration.ofMillis(50), 3, aEvents).call();

        assertThat(b[0].completed()).isEqualTo(1);
        assertThat(b[0].users()).isEqualTo(1_900);                    // since Phase 4: after A's checkpoint (batch 1)
        assertThat(a.completed()).isZero();
        assertThat(a.leasesLost()).isEqualTo(1);
        assertThat(aEvents.lost).hasValue(1);
        assertThat(aEvents.completed).isEmpty();
        assertThat(a.stoppedBy()).isEqualTo("all shards completed");
        assertThat(TestPopulation.count(dataSource, "SELECT lease_epoch FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND completed_by = 'B' AND attempts = 2")).isEqualTo(2);
        // A's committed first batch stays (B resumed after A's checkpoint); A's second batch never committed.
        assertThat(writtenAt(A_TIME)).isEqualTo(100);
        assertThat(writtenAt(B_TIME)).isEqualTo(1_900);
    }

    /** A worker that finishes its shard only after its lease expired must not complete it; the next claim does. */
    @Test
    void aShardFinishedAfterTheLeaseExpiredIsNotCompletedByTheLateWorker() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(300));
        assertThat(leases.start(cycle)).isTrue();
        RangeProcessor processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        AtomicInteger calls = new AtomicInteger();
        RangeWork lateFirstTime = (start, resume, end, guard) -> {
            RangeResult r = processor.process(start, resume, end, guard);
            if (calls.incrementAndGet() == 1) {
                try {
                    Thread.sleep(400);                                 // done, but too late to complete
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return r;
        };
        Worker.Report r = new Worker("late", cycle, leases, lateFirstTime, Duration.ofMillis(20), 3).call();

        assertThat(r.leasesLost()).isEqualTo(1);                       // the first completion was refused
        assertThat(r.completed()).isEqualTo(1);                        // its own second claim (epoch 2) completed
        assertThat(TestPopulation.count(dataSource, "SELECT lease_epoch FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND state = 'DONE' AND measured_users = 0")).isEqualTo(2);   // resumed after the end: nothing left
    }

    @Test
    void aDeadWorkersShardIsTakenOverWhenItsLeaseExpires() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(800));
        assertThat(leases.start(cycle)).isTrue();
        ShardLease dead = leases.claim(cycle, "dead").orElseThrow();   // claims, then never renews or completes

        long started = System.nanoTime();
        RangeWork processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        Worker.Report survivor = new Worker("survivor", cycle, leases, processor, Duration.ofMillis(50), 3).call();
        long waitedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(survivor.completed()).isEqualTo(1);
        assertThat(waitedMs).isGreaterThanOrEqualTo(700);              // it had to wait for the expiry
        assertThat(leases.complete(dead, 1, 1, 1)).isFalse();
        assertThat(leases.finish(cycle)).isTrue();
        assertThat(writtenAt(B_TIME)).isEqualTo(2_000);
    }

    @Test
    void aWorkerStopsAndReleasesItsShardWhenTheStrategyIsNoLongerOldOnly() throws Exception {
        long cycle = plan(4);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
        RangeWork processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        Worker.Report r = new Worker("w", cycle, leases, processor, Duration.ofMillis(50), 3).call();

        assertThat(r.stoppedBy()).startsWith("refused");
        assertThat(leases.progress(cycle)).isEqualTo(new LeaseStore.Progress(4, 0, 0, 0, 4));   // released, nothing held
        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'OLD_ONLY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
    }

    @Test
    void anUnexpectedFailureReleasesTheShardAndStopsOnlyThatWorker() throws Exception {
        long cycle = plan(2);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork broken = (start, resume, end, guard) -> {
            throw new IllegalStateException("disk on fire");
        };
        RecordedEvents events = new RecordedEvents();
        Worker.Report r = new Worker("w", cycle, leases, broken, Duration.ofMillis(50), 3, events).call();
        assertThat(r.stoppedBy()).isEqualTo("failed: disk on fire");
        assertThat(events.failures).containsExactly("PENDING");
        assertThat(leases.progress(cycle)).isEqualTo(new LeaseStore.Progress(2, 0, 0, 0, 2));   // one failure: PENDING
    }

    /**
     * Sweep after I3a (row 52): an unavailable store (here a connection error, SQLSTATE 08003, as after a PostgreSQL
     * restart) is waited out: no failure is recorded against the shard, and the worker completes it.
     */
    @Test
    void aStoreOutageIsWaitedOutAndRecordsNoFailure() throws Exception {
        long cycle = plan(2);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(300));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(B_TIME, ZoneOffset.UTC), cycle);
        AtomicInteger calls = new AtomicInteger();
        RangeWork flaky = (start, resume, end, guard) -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("range failed", new SQLException("Connection is closed", "08003"));
            }
            return processor.process(start, resume, end, guard);
        };
        RecordedEvents events = new RecordedEvents();
        Worker.Report r = new Worker("w", cycle, leases, flaky, Duration.ofMillis(50), 3, events, Duration.ofSeconds(30))
                .call();

        assertThat(r.stoppedBy()).isEqualTo("all shards completed");
        assertThat(r.completed()).isEqualTo(2);
        assertThat(events.outages).hasValue(1);
        assertThat(events.failures).isEmpty();
        assertThat(TestPopulation.count(dataSource, "SELECT sum(failures) FROM refresh.shards WHERE cycle_id = " + cycle))
                .isZero();
        assertThat(writtenAt(B_TIME)).isEqualTo(2_000);
    }

    /** A store that stays unreachable (claims fail too) ends the worker after work.store-outage-wait. */
    @Test
    void aStoreThatStaysDownEndsTheWorkerAfterTheWait() throws Exception {
        long cycle = plan(1);
        PGSimpleDataSource unreachable = new PGSimpleDataSource();
        unreachable.setUrl("jdbc:postgresql://127.0.0.1:1/none?connectTimeout=1");
        LeaseStore down = new LeaseStore(unreachable, Duration.ofSeconds(30));
        RecordedEvents events = new RecordedEvents();
        RangeWork never = (start, resume, end, guard) -> {
            throw new AssertionError("nothing can be claimed");
        };
        long t0 = System.nanoTime();
        Worker.Report r = new Worker("w", cycle, down, never, Duration.ofMillis(50), 3, events, Duration.ofMillis(500))
                .call();
        assertThat(r.stoppedBy()).startsWith("failed: the store was unavailable for longer than");
        assertThat(events.outages).hasValue(1);
        assertThat((System.nanoTime() - t0) / 1_000_000).isBetween(500L, 10_000L);
    }

    /**
     * A shard that keeps breaking its connection while claims work is the shard's fault: after OUTAGE_STRIKES in a row
     * it is recorded as failures like any other error, and ends FAILED (no endless retry).
     */
    @Test
    void aShardThatKeepsBreakingItsConnectionIsRecordedAsFailing() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(200));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork breaks = (start, resume, end, guard) -> {
            throw new IllegalStateException("range failed", new SQLException("the database system is shutting down",
                    "57P03"));
        };
        RecordedEvents events = new RecordedEvents();
        Worker.Report r = new Worker("w", cycle, leases, breaks, Duration.ofMillis(50), 1, events, Duration.ofSeconds(30))
                .call();
        assertThat(r.stoppedBy()).startsWith("failed:");
        assertThat(events.failures).containsExactly("FAILED");
        assertThat(TestPopulation.count(dataSource, "SELECT failures FROM refresh.shards WHERE cycle_id = " + cycle))
                .isEqualTo(1);
        assertThat(Worker.storeUnavailable(new IllegalStateException(new SQLException("x", "57P01")))).isTrue();
        assertThat(Worker.storeUnavailable(new IllegalStateException(new SQLException("x", "23505")))).isFalse();
        assertThat(Worker.storeUnavailable(new IllegalStateException(new SQLException("x")))).isFalse();
    }

    /** A DataSource that fails every new connection with "connection refused" (SQLSTATE 08001) while {@code down}. */
    static DataSource toggling(DataSource real, AtomicBoolean down, String sqlState) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getConnection") && down.get()) {
                        throw new SQLException("store down (test)", sqlState);
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** An error that is not an outage (here a broken query, SQLSTATE XX000) is not waited out: it ends the worker. */
    @Test
    void aClaimErrorThatIsNotAnOutageIsRaised() {
        long cycle = plan(1);
        LeaseStore broken = new LeaseStore(toggling(dataSource, new AtomicBoolean(true), "XX000"), Duration.ofSeconds(30));
        RangeWork never = (start, resume, end, guard) -> {
            throw new AssertionError("nothing can be claimed");
        };
        assertThatThrownBy(() -> new Worker("w", cycle, broken, never, Duration.ofMillis(50), 3).call())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("store down (test)");
    }

    /** work.store-outage-wait = 0s: an outage during a shard ends the worker at once, recording nothing. */
    @Test
    void withNoOutageWaitTheWorkerGivesUpAtOnce() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork outage = (start, resume, end, guard) -> {
            throw new IllegalStateException("range failed", new SQLException("Connection is closed", "08003"));
        };
        Worker.Report r = new Worker("w", cycle, leases, outage, Duration.ofMillis(50), 3, WorkerEvents.NONE,
                Duration.ZERO).call();
        assertThat(r.stoppedBy()).startsWith("failed: the store was unavailable");
        assertThat(TestPopulation.count(dataSource, "SELECT failures FROM refresh.shards WHERE cycle_id = " + cycle))
                .isZero();
    }

    /** The store goes down while a shard fails for its own reason: recording that failure is itself an outage. */
    @Test
    void aFailureThatCannotBeRecordedBecauseTheStoreIsDownIsAnOutage() throws Exception {
        long cycle = plan(1);
        AtomicBoolean down = new AtomicBoolean();
        LeaseStore leases = new LeaseStore(toggling(dataSource, down, "08001"), Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeWork bugThenDown = (start, resume, end, guard) -> {
            down.set(true);
            throw new IllegalStateException("a bug in the shard");
        };
        Worker.Report r = new Worker("w", cycle, leases, bugThenDown, Duration.ofMillis(50), 3, WorkerEvents.NONE,
                Duration.ZERO).call();
        assertThat(r.stoppedBy()).startsWith("failed: the store was unavailable");
        down.set(false);
        assertThat(TestPopulation.count(dataSource, "SELECT failures FROM refresh.shards WHERE cycle_id = " + cycle))
                .isZero();
    }

    /** What a worker reported, for the metrics' contract. */
    static final class RecordedEvents implements WorkerEvents {
        final List<RangeResult> completed = new CopyOnWriteArrayList<>();
        final AtomicInteger lost = new AtomicInteger();
        final List<String> failures = new CopyOnWriteArrayList<>();
        final AtomicInteger outages = new AtomicInteger();

        @Override
        public void storeOutage() {
            outages.incrementAndGet();
        }

        @Override
        public void shardCompleted(RangeResult result) {
            completed.add(result);
        }

        @Override
        public void leaseLost() {
            lost.incrementAndGet();
        }

        @Override
        public void shardFailed(String newState) {
            failures.add(newState);
        }
    }

    private long plan(int shards) {
        UserCostReader reader = new UserCostReader(dataSource);
        UserCostReader.Totals totals = reader.totals();
        double target = ShardPlanner.targetFor(PlanStrategy.EQUAL_USERS, model, totals.users(), totals.orders(), shards);
        var specs = reader.withUsers(it -> ShardPlanner.plan(it, model, PlanStrategy.EQUAL_USERS, target));
        assertThat(specs).hasSize(shards);
        return new PlanStore(dataSource).save(PlanStrategy.EQUAL_USERS, target, model, totals, specs);
    }

    private long writtenAt(Instant t) throws SQLException {
        return TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE updated_at = '" + t + "'");
    }
}

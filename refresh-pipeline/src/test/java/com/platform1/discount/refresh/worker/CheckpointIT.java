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
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The checkpoint table: state, last key, heartbeat; resume after a crash; bounded failures. */
class CheckpointIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 23L);
    private static final Instant FIRST = Instant.parse("2026-12-05T01:00:00Z");
    private static final Instant SECOND = Instant.parse("2026-12-05T02:00:00Z");
    private static final ProcessProperties BATCHES_OF_100 = new ProcessProperties(100, 500);

    private final DataSource dataSource = TestDatabase.dataSource();
    private CostModel model;

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, false);   // every write is an insert
        model = new CostModelStore(dataSource).save(new LeastSquares.Fit(0, 20, 1, 1), 3, 10, 10);
    }

    /**
     * A worker crashes inside its 4th batch: the checkpoint is exactly the 3rd batch's last user, the 300 users of the
     * first 3 batches are written and the 4th batch is not. The next owner resumes after the checkpoint.
     */
    @Test
    void theCheckpointCommitsWithItsBatchAndTheNextOwnerResumesAfterIt() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeProcessor first = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(FIRST, ZoneOffset.UTC), cycle);
        AtomicInteger batches = new AtomicInteger();
        RangeWork crashesInBatch4 = (start, resume, end, guard) -> first.process(start, resume, end, (c, lastKey) -> {
            guard.check(c, lastKey);                      // lease renewed, checkpoint written ...
            if (batches.incrementAndGet() == 4) {
                throw new IllegalStateException("crash");  // ... and rolled back with this batch
            }
        });

        Worker.Report a = new Worker("A", cycle, leases, crashesInBatch4, Duration.ofMillis(20), 3).call();
        assertThat(a.stoppedBy()).isEqualTo("failed: crash");
        String checkpoint = string("SELECT last_key FROM refresh.shards WHERE cycle_id = " + cycle);
        assertThat(checkpoint).isEqualTo(string("SELECT user_id FROM known_users ORDER BY user_id OFFSET 299 LIMIT 1"));
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND state = 'PENDING' AND failures = 1 AND heartbeat_at IS NOT NULL AND last_error = 'crash'")).isEqualTo(1);
        assertThat(writtenAt(FIRST)).isEqualTo(300);

        RangeProcessor second = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(SECOND, ZoneOffset.UTC), cycle);
        Worker.Report b = new Worker("B", cycle, leases, second, Duration.ofMillis(20), 3).call();

        assertThat(b.completed()).isEqualTo(1);
        assertThat(b.users()).isEqualTo(1_700);                  // only what came after the checkpoint
        assertThat(writtenAt(FIRST)).isEqualTo(300);             // the first owner's committed work was not redone
        assertThat(writtenAt(SECOND)).isEqualTo(1_700);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND state = 'DONE' AND attempts = 2 AND measured_users = 1700")).isEqualTo(1);
        assertThat(leases.finish(cycle)).isTrue();
    }

    /** A crash after the last batch committed but before the completion: the next owner finds nothing left, completes. */
    @Test
    void aCrashBetweenTheLastBatchAndTheCompletionLeavesNothingToRedo() throws Exception {
        long cycle = plan(1);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofMillis(500));
        assertThat(leases.start(cycle)).isTrue();
        RangeProcessor processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(FIRST, ZoneOffset.UTC), cycle);
        ShardLease dying = leases.claim(cycle, "dying").orElseThrow();
        RangeResult done = processor.process(dying.startKey(), null, dying.endKey(), (c, k) -> leases.renew(c, dying, k));
        assertThat(done.users()).isEqualTo(2_000);               // all written, then the process dies: no complete()

        Thread.sleep(600);                                        // its lease expires
        Worker.Report next = new Worker("next", cycle, leases, processor, Duration.ofMillis(20), 3).call();
        assertThat(next.completed()).isEqualTo(1);
        assertThat(next.users()).isZero();                       // resumed after the last user: nothing left
        assertThat(leases.finish(cycle)).isTrue();
    }

    /** A shard that always fails is FAILED after 3 failures; workers then stop; retry-failed brings it back. */
    @Test
    void aPoisonShardIsFailedAfterMaxFailuresAndRetryFailedBringsItBack() throws Exception {
        long cycle = plan(2);
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(30));
        assertThat(leases.start(cycle)).isTrue();
        RangeProcessor processor = new RangeProcessor(dataSource, BATCHES_OF_100, Clock.fixed(SECOND, ZoneOffset.UTC), cycle);
        int poison = (int) TestPopulation.count(dataSource, "SELECT shard_no FROM refresh.shards WHERE cycle_id = "
                + cycle + " ORDER BY est_cost_us DESC, shard_no LIMIT 1");   // the first one claimed
        RangeWork poisoned = (start, resume, end, guard) -> {
            if (start == null ? poison == 1 : poison != 1) {
                throw new IllegalStateException("poison row");
            }
            return processor.process(start, resume, end, guard);
        };

        for (int attempt = 1; attempt <= 3; attempt++) {
            Worker.Report r = new Worker("w" + attempt, cycle, leases, poisoned, Duration.ofMillis(20), 3).call();
            assertThat(r.stoppedBy()).as("attempt %d", attempt).isEqualTo("failed: poison row");
        }
        assertThat(leases.failedShards(cycle)).containsExactly(new LeaseStore.FailedShard(poison, 3, "poison row"));
        Worker.Report idle = new Worker("w4", cycle, leases, poisoned, Duration.ofMillis(20), 3).call();
        assertThat(idle.stoppedBy()).isEqualTo("only FAILED shards left");
        assertThat(idle.completed()).isEqualTo(1);                // the healthy shard
        assertThat(leases.finish(cycle)).isFalse();

        assertThat(leases.retryFailed(cycle)).isEqualTo(1);
        Worker.Report fixed = new Worker("w5", cycle, leases, processor, Duration.ofMillis(20), 3).call();
        assertThat(fixed.completed()).isEqualTo(1);
        assertThat(leases.finish(cycle)).isTrue();
        assertThat(writtenAt(SECOND)).isEqualTo(2_000);
    }

    @Test
    void theDatabaseRefusesAContradictoryState() {
        long cycle = plan(1);
        assertThatThrownBy(() -> TestPopulation.execute(dataSource,
                "UPDATE refresh.shards SET state = 'DONE' WHERE cycle_id = " + cycle))
                .isInstanceOf(SQLException.class);                 // DONE needs completed_at
        assertThatThrownBy(() -> TestPopulation.execute(dataSource,
                "UPDATE refresh.shards SET state = 'RUNNING' WHERE cycle_id = " + cycle))
                .isInstanceOf(SQLException.class);                 // RUNNING needs a lease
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

    private String string(String sql) throws SQLException {
        try (var c = dataSource.getConnection(); var s = c.createStatement(); var rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}

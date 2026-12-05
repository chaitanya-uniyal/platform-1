package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.calibrate.LeastSquares;
import com.platform1.discount.refresh.plan.CostModel;
import com.platform1.discount.refresh.plan.CostModelStore;
import com.platform1.discount.refresh.plan.PlanStore;
import com.platform1.discount.refresh.plan.PlanStrategy;
import com.platform1.discount.refresh.plan.ShardSpec;
import com.platform1.discount.refresh.plan.UserCostReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LeaseStoreIT {

    private final DataSource dataSource = TestDatabase.dataSource();
    private CostModel model;

    @BeforeEach
    void empty() throws SQLException {
        TestPopulation.seed(dataSource, TestPopulation.of(10, 1L));
        model = new CostModelStore(dataSource).save(new LeastSquares.Fit(0, 1, 1, 1), 3, 10, 10);
    }

    @Test
    void claimsTheMostExpensiveShardFirstAndAnExpiredLeaseGoesToTheNextClaimerWithANewEpoch() throws Exception {
        long cycle = plan(3, i -> i == 2 ? 900.0 : 100.0 * i);   // costs: 100, 900, 300
        LeaseStore shortLeases = new LeaseStore(dataSource, Duration.ofMillis(300));

        ShardLease a = shortLeases.claim(cycle, "a").orElseThrow();
        assertThat(a.shardNo()).isEqualTo(2);
        assertThat(a.epoch()).isEqualTo(1);
        assertThat(shortLeases.claim(cycle, "b").orElseThrow().shardNo()).isEqualTo(3);
        assertThat(shortLeases.claim(cycle, "c").orElseThrow().shardNo()).isEqualTo(1);
        assertThat(shortLeases.claim(cycle, "d")).isEmpty();          // all three held

        Thread.sleep(400);                                            // every lease expires (no progress)
        ShardLease takeover = shortLeases.claim(cycle, "d").orElseThrow();
        assertThat(takeover.shardNo()).isEqualTo(2);
        assertThat(takeover.epoch()).isEqualTo(2);
        assertThat(shortLeases.complete(a, 1, 1, 1)).isFalse();      // the old owner is fenced out
        assertThat(shortLeases.complete(takeover, 5, 4, 3)).isTrue();
        assertThat(shortLeases.complete(takeover, 5, 4, 3)).isFalse(); // completed once
        assertThat(TestPopulation.count(dataSource, "SELECT attempts FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND shard_no = 2 AND completed_by = 'd' AND lease_expires_at IS NULL AND measured_ms = 5")).isEqualTo(2);
    }

    @Test
    void renewalWorksInsideTheCallersTransactionOnlyWhileTheLeaseIsHeld() throws Exception {
        long cycle = plan(1, i -> 1.0);
        LeaseStore store = new LeaseStore(dataSource, Duration.ofMillis(300));
        ShardLease lease = store.claim(cycle, "a").orElseThrow();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            store.renew(c, lease, null);                               // held: extended
            c.commit();
            Thread.sleep(400);                                         // expired, nobody took it
            assertThatThrownBy(() -> store.renew(c, lease, null)).isInstanceOf(LeaseLostException.class);
            c.rollback();
        }
        ShardLease next = store.claim(cycle, "b").orElseThrow();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            assertThatThrownBy(() -> store.renew(c, lease, null)).isInstanceOf(LeaseLostException.class)
                    .hasMessageContaining("epoch 1");                  // taken over: the old epoch is refused
            store.renew(c, next, null);
            c.commit();
        }
    }

    /** The concurrency property: however many claimers race, each shard is handed out exactly once. */
    @Test
    void sixteenConcurrentClaimersNeverGetTheSameShard() throws Exception {
        long cycle = plan(200, i -> (double) (i % 17));
        LeaseStore store = new LeaseStore(dataSource, Duration.ofMinutes(5));
        ConcurrentLinkedQueue<Integer> claimed = new ConcurrentLinkedQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        for (int t = 0; t < 16; t++) {
            String owner = "t" + t;
            pool.submit(() -> {
                go.await();
                for (Optional<ShardLease> l = store.claim(cycle, owner); l.isPresent(); l = store.claim(cycle, owner)) {
                    claimed.add(l.get().shardNo());
                }
                return null;
            });
        }
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        assertThat(claimed).hasSize(200).doesNotHaveDuplicates();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND (attempts <> 1 OR lease_epoch <> 1)")).isZero();
    }

    @Test
    void aReleasedLeaseIsClaimableAtOnceAndTheCycleMovesThroughItsStates() {
        long cycle = plan(2, i -> 1.0);
        LeaseStore store = new LeaseStore(dataSource, Duration.ofMinutes(5));
        assertThat(store.status(cycle)).contains("PLANNED");
        assertThat(store.start(cycle)).isTrue();
        assertThat(store.start(cycle)).isTrue();                       // a second process joining
        assertThat(store.status(cycle)).contains("RUNNING");

        ShardLease one = store.claim(cycle, "a").orElseThrow();
        ShardLease two = store.claim(cycle, "a").orElseThrow();
        store.release(one);
        ShardLease again = store.claim(cycle, "b").orElseThrow();
        assertThat(again.shardNo()).isEqualTo(one.shardNo());
        assertThat(store.progress(cycle)).isEqualTo(new LeaseStore.Progress(2, 0, 2, 0, 0));

        assertThat(store.complete(again, 1, 1, 1)).isTrue();
        assertThat(store.finish(cycle)).isFalse();                     // shard two is still open
        assertThat(store.complete(two, 1, 1, 1)).isTrue();
        assertThat(store.progress(cycle).done()).isTrue();
        assertThat(store.finish(cycle)).isTrue();
        assertThat(store.start(cycle)).isFalse();                      // DONE cannot run again
        assertThat(store.status(cycle + 1)).isEmpty();
        assertThatThrownBy(() -> new LeaseStore(dataSource, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aFailureIsRecordedOnlyByTheHolderAndLongOrMissingMessagesAreKeptShort() throws SQLException {
        long cycle = plan(1, i -> 1.0);
        LeaseStore store = new LeaseStore(dataSource, Duration.ofMinutes(5));
        ShardLease first = store.claim(cycle, "a").orElseThrow();
        assertThat(store.fail(first, null, 3)).contains("PENDING");
        ShardLease second = store.claim(cycle, "b").orElseThrow();
        assertThat(store.fail(first, "late", 3)).isEmpty();            // not held any more
        assertThat(store.fail(second, "x".repeat(5_000), 2)).contains("FAILED");
        assertThat(TestPopulation.count(dataSource, "SELECT length(last_error) FROM refresh.shards WHERE cycle_id = "
                + cycle)).isEqualTo(2_000);
    }

    /** A database that cannot be reached gives a clear error naming the operation, never a silent "no shard". */
    @Test
    void anUnreachableDatabaseFailsEveryOperationWithAClearError() {
        org.postgresql.ds.PGSimpleDataSource down = new org.postgresql.ds.PGSimpleDataSource();
        down.setUrl("jdbc:postgresql://127.0.0.1:1/none?connectTimeout=1");
        LeaseStore store = new LeaseStore(down, Duration.ofSeconds(1));
        ShardLease lease = new ShardLease(1, 1, null, null, null, 1, "a");
        for (Runnable r : List.<Runnable>of(() -> store.claim(1, "a"), () -> store.complete(lease, 1, 1, 1),
                () -> store.release(lease), () -> store.progress(1), () -> store.status(1), () -> store.start(1),
                () -> store.fail(lease, "x", 3), () -> store.failedShards(1), () -> store.retryFailed(1))) {
            assertThatThrownBy(r::run).isInstanceOf(IllegalStateException.class).hasMessageContaining("failed");
        }
    }

    private long plan(int shards, java.util.function.IntFunction<Double> cost) {
        List<ShardSpec> specs = new ArrayList<>();
        for (int i = 1; i <= shards; i++) {
            specs.add(new ShardSpec(i, i == 1 ? null : String.format("k%04d", i), i == shards ? null : String.format("k%04d", i + 1),
                    1, 1, cost.apply(i)));
        }
        return new PlanStore(dataSource).save(PlanStrategy.COST, 1, model, new UserCostReader.Totals(shards, shards), specs);
    }
}

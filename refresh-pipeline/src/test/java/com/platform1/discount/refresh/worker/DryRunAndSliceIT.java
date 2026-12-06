package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.RefreshPipelineApplication;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.metrics.CycleOutcome;
import com.platform1.discount.refresh.process.BatchGuard;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.process.RangeProcessor;
import com.platform1.discount.refresh.process.RangeWork;
import com.platform1.discount.refresh.process.WriteThrottle;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * I3a Phase 8, the rollout: a DRY_RUN cycle computes and counts what a real cycle would change and writes nothing; a
 * real cycle then changes exactly that; a slice [from, to) touches only its users. The SYNTHETIC "rule change" swaps
 * the stored tier of every 7th user (same version, other content: the refresh must change it back).
 */
class DryRunAndSliceIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 41L);
    /** Rows that differ from what their history implies (verify_cycle.sql's check, the same SQL rule). */
    private static final String DIFFERS = """
            SELECT count(*) FROM (
                SELECT user_id, count(*) FILTER (WHERE status IN ('PLACED', 'REFUNDED')) AS countable,
                       max(state_version) AS version
                FROM refresh.order_history%s GROUP BY user_id) i
            LEFT JOIN entitlements e USING (user_id)
            WHERE e.user_id IS NULL OR e.version < i.version
               OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM
                   (i.countable = 0, CASE WHEN i.countable = 0 THEN 'NONE' WHEN i.countable < 3 THEN 'BRONZE'
                                          WHEN i.countable < 10 THEN 'SILVER' ELSE 'GOLD' END))""";
    private static final String SNAPSHOT = "SELECT hashtext(string_agg(user_id || first_order_eligible || repeat_tier "
            + "|| version || updated_at || coalesce(refresh_cycle_id, -1), ',' ORDER BY user_id)) FROM entitlements";

    private final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void ruleChange() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION);
        TestPopulation.execute(dataSource, "INSERT INTO refresh.cost_models (per_range_us, per_user_us, per_order_us, "
                + "r_squared, sample_ranges, sample_users, sample_orders) VALUES (500, 20, 2, 0.99, 10, 1000, 4000)");
        TestPopulation.execute(dataSource, "UPDATE entitlements SET repeat_tier = CASE repeat_tier WHEN 'NONE' THEN 'GOLD' "
                + "WHEN 'GOLD' THEN 'NONE' WHEN 'BRONZE' THEN 'SILVER' ELSE 'BRONZE' END "
                + "WHERE substr(user_id, 5)::int % 7 = 0");
        // And the first 3 users lose their row (a missed insert): the refresh must create it.
        TestPopulation.execute(dataSource, "DELETE FROM entitlements WHERE substr(user_id, 5)::int <= 3");
    }

    @Test
    void aDryRunCountsExactlyWhatTheRealCycleThenChangesAndWritesNothing() throws SQLException {
        long differing = all();
        assertThat(differing).isPositive().isLessThanOrEqualTo(2_000 / 7 + 3);   // every 7th user + 3 missing rows
        long before = TestPopulation.count(dataSource, SNAPSHOT);

        long dry = plan("--plan.shards=6", "--plan.dry-run=true");
        assertThat(run("work", "--work.cycle-id=" + dry, "--work.workers=2")).isEqualTo(PipelineCommand.OK);
        assertThat(TestPopulation.count(dataSource, SNAPSHOT)).isEqualTo(before);                 // nothing written
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE xmax <> '0'")).isZero();
        assertThat(changedRows(dry)).isEqualTo(differing);
        // Sweep after I3a (row 57): a sample of WHAT would change, one user per batch, each a real differing row.
        long samples = TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.dry_run_samples WHERE cycle_id = " + dry);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.dry_run_samples WHERE cycle_id = " + dry
                + " AND user_id = '" + POPULATION.userId(1) + "' AND stored_version IS NULL AND stored_tier IS NULL"))
                .isEqualTo(1);                                       // the first user of the first batch has no row
        assertThat(samples).isPositive().isLessThanOrEqualTo(differing);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.dry_run_samples s JOIN entitlements e "
                + "USING (user_id) WHERE s.cycle_id = " + dry + " AND (s.stored_tier IS DISTINCT FROM e.repeat_tier "
                + "OR s.computed_tier = s.stored_tier OR s.stored_version <> s.computed_version)")).isZero();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles WHERE cycle_id = " + dry
                + " AND status = 'DONE' AND mode = 'DRY_RUN'")).isEqualTo(1);
        // A dry run refreshes nobody: it is not the "last success" the alerts read.
        assertThat(outcome(dry).lastSuccessCycleId()).isNull();

        long real = plan("--plan.shards=6");
        assertThat(run("work", "--work.cycle-id=" + real, "--work.workers=2")).isEqualTo(PipelineCommand.OK);
        assertThat(changedRows(real)).isEqualTo(differing);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE refresh_cycle_id = " + real))
                .isEqualTo(differing);
        assertThat(all()).isZero();
        assertThat(outcome(real).lastSuccessCycleId()).isEqualTo(real);

        // The comparison of the rollout: after a run that brought every row to the history, a dry run finds nothing.
        long again = plan("--plan.shards=6", "--plan.dry-run=true");
        assertThat(run("work", "--work.cycle-id=" + again, "--work.workers=2")).isEqualTo(PipelineCommand.OK);
        assertThat(changedRows(again)).isZero();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.dry_run_samples WHERE cycle_id = "
                + again)).isZero();
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.dry_run_samples WHERE cycle_id = "
                + real)).isZero();                                                   // a WRITE cycle keeps none
    }

    @Test
    void aSliceTouchesOnlyItsUsersAndItsShardsTileExactlyTheSlice() throws SQLException {
        String from = POPULATION.userId(501);
        String to = POPULATION.userId(1_501);
        long inSlice = differs(from, to);
        long outside = all() - inSlice;
        assertThat(inSlice).isPositive();
        assertThat(outside).isPositive();

        long slice = plan("--plan.shards=4", "--plan.from-key=" + from, "--plan.to-key=" + to);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles WHERE cycle_id = " + slice
                + " AND from_key = '" + from + "' AND to_key = '" + to + "'")).isEqualTo(1);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + slice
                + " AND ((shard_no = 1 AND start_key = '" + from + "') OR (end_key = '" + to + "'))")).isEqualTo(2);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + slice
                + " AND (start_key IS NULL OR end_key IS NULL)")).isZero();

        assertThat(run("work", "--work.cycle-id=" + slice, "--work.workers=2")).isEqualTo(PipelineCommand.OK);
        assertThat(differs(from, to)).isZero();
        assertThat(all()).isEqualTo(outside);                               // the rest untouched
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE refresh_cycle_id = "
                + slice + " AND (user_id < '" + from + "' OR user_id >= '" + to + "')")).isZero();
        assertThat(changedRows(slice)).isEqualTo(inSlice);
        assertThat(outcome(slice).lastSuccessCycleId()).isNull();                     // a slice is not a full refresh

        // Open-ended slices plan too; an empty or reversed slice is a usage error.
        assertThat(plan("--plan.shards=2", "--plan.from-key=" + to)).isPositive();
        assertThat(plan("--plan.shards=2", "--plan.to-key=" + from)).isPositive();
        assertThat(run("plan", "--plan.from-key=" + to, "--plan.to-key=" + from)).isEqualTo(PipelineCommand.USAGE);
    }

    /**
     * The would-change count is added in each batch's own transaction (with the checkpoint), so it stays exact when a
     * shard is taken over: A counts and commits 1 batch, stalls past its lease, B takes the shard and counts the rest;
     * A's next batch rolls back with its count.
     */
    @Test
    void theCountIsExactWhenADryRunShardIsTakenOver() throws Exception {
        long differing = all();
        long cycle = plan("--plan.shards=1", "--plan.dry-run=true");
        LeaseStore oneSecond = new LeaseStore(dataSource, Duration.ofSeconds(1));
        assertThat(oneSecond.start(cycle)).isTrue();
        ProcessProperties batchesOf100 = new ProcessProperties(100, 500);
        RangeProcessor aProcessor = new RangeProcessor(dataSource, batchesOf100, Clock.systemUTC(), cycle,
                WriteThrottle.NONE, true);
        RangeProcessor bProcessor = new RangeProcessor(dataSource, batchesOf100, Clock.systemUTC(), cycle,
                WriteThrottle.NONE, true);
        AtomicInteger aBatches = new AtomicInteger();
        List<Worker.Report> b = new ArrayList<>();
        RangeWork slowA = (start, resume, end, guard) -> aProcessor.process(start, resume, end, new BatchGuard() {
            @Override
            public void check(Connection c, String lastKey) throws SQLException {
                guard.check(c, lastKey);
            }

            @Override
            public void check(Connection c, String lastKey, long changedRows) throws SQLException {
                if (aBatches.incrementAndGet() == 2) {
                    try {
                        Thread.sleep(1_500);                                    // A stalls: its lease expires
                        b.add(new Worker("B", cycle, oneSecond, bProcessor, Duration.ofMillis(50), 3).call());
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                guard.check(c, lastKey, changedRows);
            }
        });
        Worker.Report a = new Worker("A", cycle, oneSecond, slowA, Duration.ofMillis(50), 3).call();

        assertThat(a.leasesLost()).isEqualTo(1);
        assertThat(b.get(0).completed()).isEqualTo(1);
        assertThat(changedRows(cycle)).isEqualTo(differing);
    }

    private long differs(String from, String to) throws SQLException {
        return TestPopulation.count(dataSource, DIFFERS.formatted(
                " WHERE user_id >= '" + from + "' AND user_id < '" + to + "'"));
    }

    private long all() throws SQLException {
        return TestPopulation.count(dataSource, DIFFERS.formatted(""));
    }

    private long changedRows(long cycle) {
        return new LeaseStore(dataSource, Duration.ofSeconds(10)).changedRows(cycle);
    }

    private CycleOutcome outcome(long cycle) {
        return CycleOutcome.read(dataSource, new LeaseStore(dataSource, Duration.ofSeconds(10)), cycle,
                Duration.ofHours(24));
    }

    private long plan(String... args) throws SQLException {
        List<String> all = new ArrayList<>(List.of("plan"));
        all.addAll(List.of(args));
        assertThat(run(all.toArray(String[]::new))).isEqualTo(PipelineCommand.OK);
        return TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
    }

    private static int run(String... commandArgs) {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        List<String> args = new ArrayList<>(List.of(commandArgs));
        args.add("--spring.datasource.url=" + pg.getJdbcUrl());
        args.add("--spring.datasource.username=" + pg.getUsername());
        args.add("--spring.datasource.password=" + pg.getPassword());
        args.add("--refresh.metrics.port=-1");
        return SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, args.toArray(String[]::new)));
    }
}

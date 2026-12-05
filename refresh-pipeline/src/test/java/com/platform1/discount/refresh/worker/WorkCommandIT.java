package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.RefreshPipelineApplication;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.TestPushgateway;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.containers.PostgreSQLContainer;

class WorkCommandIT {

    private final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void plannedCycle() throws SQLException {
        TestPopulation.seed(dataSource, TestPopulation.of(2_000, 17L));
        TestPopulation.execute(dataSource, "INSERT INTO refresh.cost_models (per_range_us, per_user_us, per_order_us, "
                + "r_squared, sample_ranges, sample_users, sample_orders) VALUES (500, 20, 2, 0.99, 10, 1000, 4000)");
        assertThat(run("plan", "--plan.shards=12")).isEqualTo(PipelineCommand.OK);
    }

    @Test
    void threeWorkersFinishTheCycleAndADoneCycleCannotRunAgain() throws SQLException {
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=3")).isEqualTo(PipelineCommand.OK);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles WHERE cycle_id = " + cycle
                + " AND status = 'DONE' AND started_at <= finished_at")).isEqualTo(1);
        assertThat(TestPopulation.count(dataSource, "SELECT sum(measured_users) FROM refresh.shards WHERE cycle_id = "
                + cycle)).isEqualTo(2_000);

        assertThat(run("work", "--work.cycle-id=" + cycle)).isEqualTo(PipelineCommand.USAGE);   // DONE
        assertThat(run("work", "--work.cycle-id=" + (cycle + 1))).isEqualTo(PipelineCommand.USAGE);
    }

    /**
     * The operator's path: a FAILED shard makes the run exit 1 (the rest completes); retry-failed then finishes it.
     * Phase 8: each run's end pushes the cycle's state to the Pushgateway, where the alert reads it after the exit.
     */
    @Test
    void aFailedShardFailsTheRunAndRetryFailedFinishesTheCycle() throws Exception {
        TestPushgateway.clear();
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        TestPopulation.execute(dataSource, "UPDATE refresh.shards SET state = 'FAILED', failures = 3, failed_at = now(), "
                + "last_error = 'poison row' WHERE cycle_id = " + cycle + " AND shard_no = 5");

        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2")).isEqualTo(PipelineCommand.FAILED);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cycle
                + " AND state = 'DONE'")).isEqualTo(TestPopulation.count(dataSource,
                "SELECT count(*) - 1 FROM refresh.shards WHERE cycle_id = " + cycle));
        assertThat(TestPushgateway.metrics()).contains(
                "refresh_cycle_shards{instance=\"\",job=\"refresh_cycle\",state=\"failed\"} 1",
                "refresh_cycle_id{instance=\"\",job=\"refresh_cycle\"} " + cycle);

        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2", "--work.retry-failed=true"))
                .isEqualTo(PipelineCommand.OK);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles WHERE cycle_id = " + cycle
                + " AND status = 'DONE'")).isEqualTo(1);
        assertThat(TestPushgateway.metrics()).contains(
                "refresh_cycle_shards{instance=\"\",job=\"refresh_cycle\",state=\"failed\"} 0",
                "refresh_cycle_last_success_cycle_id{instance=\"\",job=\"refresh_cycle\"} " + cycle,
                "refresh_cycle_interval_seconds{instance=\"\",job=\"refresh_cycle\"} 86400");
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.max-failures=0")).isEqualTo(PipelineCommand.USAGE);
    }

    /** One running cycle at a time (refresh V5): a second planned cycle is refused while the first is RUNNING. */
    @Test
    void aSecondCycleCannotStartWhileOneIsRunning() throws SQLException {
        long first = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        assertThat(run("plan", "--plan.shards=4")).isEqualTo(PipelineCommand.OK);
        long second = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        TestPopulation.execute(dataSource, "UPDATE refresh.cycles SET status = 'RUNNING', started_at = now() "
                + "WHERE cycle_id = " + first);
        assertThat(run("work", "--work.cycle-id=" + second, "--work.workers=1")).isEqualTo(PipelineCommand.REFUSED);
        assertThat(run("work", "--work.cycle-id=" + first, "--work.workers=2")).isEqualTo(PipelineCommand.OK);
        assertThat(run("work", "--work.cycle-id=" + second, "--work.workers=1")).isEqualTo(PipelineCommand.OK);
    }

    @Test
    void withoutDiscountServicesV16TheWorkIsRefused() throws SQLException {
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        TestPopulation.execute(dataSource, "ALTER TABLE entitlements DROP COLUMN refresh_cycle_id");
        try {
            assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=1")).isEqualTo(PipelineCommand.REFUSED);
        } finally {
            TestPopulation.execute(dataSource, "ALTER TABLE entitlements ADD COLUMN refresh_cycle_id bigint "
                    + "CHECK (refresh_cycle_id >= 0)");
        }
    }

    @Test
    void badSettingsAreUsageErrorsAndADualStrategyIsRefused() throws SQLException {
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=0")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2",
                "--spring.datasource.hikari.maximum-pool-size=4")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.lease-ttl=0s")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.lease-ttl=-1s")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.poll-interval=-1ms")).isEqualTo(PipelineCommand.USAGE);

        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2")).isEqualTo(PipelineCommand.REFUSED);
        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'OLD_ONLY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
    }

    /**
     * Phase 6. A throttle that could keep a worker waiting longer than half its lease is refused before anything runs
     * (8 workers x 1,000 rows at 1,000 rows/s = 8 s > 10 s / 2); a throttled cycle completes at its rate.
     */
    @Test
    void aThrottleThatCouldOutwaitTheLeaseIsRefusedAndAThrottledCycleCompletes() throws SQLException {
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=8", "--throttle.min-rows-per-second=1000"))
                .isEqualTo(PipelineCommand.USAGE);
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2", "--throttle.adaptive=false",
                "--throttle.max-rows-per-second=100", "--throttle.min-rows-per-second=100"))
                .isEqualTo(PipelineCommand.USAGE);   // not adaptive: the fixed cap is the lowest rate
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles WHERE cycle_id = " + cycle
                + " AND status = 'PLANNED'")).isEqualTo(1);

        TestPopulation.execute(dataSource, "DELETE FROM entitlements");   // 2,000 rows to write
        long t0 = System.nanoTime();
        assertThat(run("work", "--work.cycle-id=" + cycle, "--work.workers=2", "--throttle.adaptive=false",
                "--throttle.max-rows-per-second=4000")).isEqualTo(PipelineCommand.OK);
        assertThat(System.nanoTime() - t0).isGreaterThanOrEqualTo(450_000_000L);   // 2,000 rows at 4,000/s from empty
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE refresh_cycle_id = " + cycle))
                .isEqualTo(2_000);
    }

    private static int run(String... commandArgs) {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        List<String> args = new ArrayList<>(List.of(commandArgs));
        args.add("--spring.datasource.url=" + pg.getJdbcUrl());
        args.add("--spring.datasource.username=" + pg.getUsername());
        args.add("--spring.datasource.password=" + pg.getPassword());
        args.add("--refresh.metrics.port=0");                           // a free port: the live endpoint runs too
        args.add("--refresh.metrics.pushgateway=" + TestPushgateway.url());
        return SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, args.toArray(String[]::new)));
    }
}

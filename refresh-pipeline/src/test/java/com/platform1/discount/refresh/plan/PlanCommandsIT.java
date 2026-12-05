package com.platform1.discount.refresh.plan;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.RefreshPipelineApplication;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.containers.PostgreSQLContainer;

/** plan, measure-plan and calibrate as packaged: the application with real arguments and exit codes. */
class PlanCommandsIT {

    private final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, TestPopulation.of(2_000, 9L));
    }

    @Test
    void planNeedsACostModelThenPlansContiguousShardsAndMeasurePlanProcessesEveryUser() throws SQLException {
        assertThat(run("plan")).isEqualTo(PipelineCommand.REFUSED);   // no cost model yet

        TestPopulation.execute(dataSource, "INSERT INTO refresh.cost_models (per_range_us, per_user_us, per_order_us, "
                + "r_squared, sample_ranges, sample_users, sample_orders) VALUES (500, 20, 2, 0.99, 10, 1000, 4000)");
        assertThat(run("plan", "--plan.shards=8")).isEqualTo(PipelineCommand.OK);
        assertThat(run("plan", "--plan.shards=8", "--plan.strategy=EQUAL_USERS")).isEqualTo(PipelineCommand.OK);

        long cost = TestPopulation.count(dataSource, "SELECT min(cycle_id) FROM refresh.cycles");
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles")).isEqualTo(2);
        assertThat(TestPopulation.count(dataSource, "SELECT sum(users) FROM refresh.shards WHERE cycle_id = " + cost))
                .isEqualTo(2_000);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cost
                + " AND end_key IS NULL")).isEqualTo(1);

        assertThat(run("measure-plan", "--plan.cycle-id=" + cost)).isEqualTo(PipelineCommand.OK);
        assertThat(TestPopulation.count(dataSource, "SELECT sum(measured_users) FROM refresh.shards WHERE cycle_id = "
                + cost)).isEqualTo(2_000);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.shards WHERE cycle_id = " + cost
                + " AND (measured_ms IS NULL OR measured_users <> users OR measured_orders <> orders)")).isZero();
    }

    @Test
    void usageErrorsAndRefusals() throws SQLException {
        assertThat(run("measure-plan", "--plan.cycle-id=999")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("plan", "--plan.shards=0")).isEqualTo(PipelineCommand.USAGE);

        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
        assertThat(run("calibrate", "--calibrate.candidate-ranges=20", "--calibrate.sample-ranges=5",
                "--calibrate.heavy-ranges=1", "--calibrate.warmup-ranges=0")).isEqualTo(PipelineCommand.REFUSED);
        TestPopulation.execute(dataSource, "INSERT INTO refresh.cost_models (per_range_us, per_user_us, per_order_us, "
                + "r_squared, sample_ranges, sample_users, sample_orders) VALUES (500, 20, 2, 0.99, 10, 1000, 4000)");
        assertThat(run("plan", "--plan.shards=4")).isEqualTo(PipelineCommand.OK);   // planning writes no entitlement
        long cycle = TestPopulation.count(dataSource, "SELECT max(cycle_id) FROM refresh.cycles");
        assertThat(run("measure-plan", "--plan.cycle-id=" + cycle)).isEqualTo(PipelineCommand.REFUSED);
        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'OLD_ONLY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
    }

    private static int run(String... commandArgs) {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        List<String> args = new ArrayList<>(List.of(commandArgs));
        args.add("--spring.datasource.url=" + pg.getJdbcUrl());
        args.add("--spring.datasource.username=" + pg.getUsername());
        args.add("--spring.datasource.password=" + pg.getPassword());
        return SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, args.toArray(String[]::new)));
    }
}

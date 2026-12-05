package com.platform1.discount.refresh.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.RefreshPipelineApplication;
import com.platform1.discount.refresh.TestDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.containers.PostgreSQLContainer;

/** The packaged behaviour: the application started with real arguments, Flyway included, exit codes as scripts see them. */
class SeedOrdersCommandIT {

    private static final String AS_OF = "2026-11-30T00:00:00Z";
    private static final SyntheticPopulation POPULATION = new SyntheticPopulation(
            new PopulationParameters(500, 1.0, 4.0, 0.10, 730, 7L, Instant.parse(AS_OF)));

    private final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void knownUsersHoldThePopulation() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("TRUNCATE refresh.order_history, known_users");
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement s = c.prepareStatement("INSERT INTO known_users (user_id, created_at) VALUES (?, ?)")) {
            for (SyntheticUser u : POPULATION) {
                s.setString(1, u.userId());
                s.setTimestamp(2, Timestamp.from(u.registeredAt()));
                s.addBatch();
            }
            s.executeBatch();
        }
    }

    @Test
    void seedsThenRefusesARepeatThenReplaces() throws SQLException {
        assertThat(run("seed-orders", "--seed.as-of=" + AS_OF)).isEqualTo(PipelineCommand.OK);
        long rows = count();
        assertThat(rows).isPositive();

        assertThat(run("seed-orders", "--seed.as-of=" + AS_OF)).isEqualTo(PipelineCommand.REFUSED);
        assertThat(run("seed-orders", "--seed.as-of=" + AS_OF, "--seed.replace=true")).isEqualTo(PipelineCommand.OK);
        assertThat(count()).isEqualTo(rows);
    }

    @Test
    void aMissingAsOfIsAUsageErrorAndTheWrongOneIsRefused() throws SQLException {
        assertThat(run("seed-orders")).isEqualTo(PipelineCommand.USAGE);
        assertThat(run("seed-orders", "--seed.as-of=2026-12-01T00:00:00Z")).isEqualTo(PipelineCommand.REFUSED);
        assertThat(run("seed-orders", "--seed.as-of=" + AS_OF, "--seed.users=0")).isEqualTo(PipelineCommand.USAGE);
        assertThat(count()).isZero();
    }

    @Test
    void anUnknownCommandIsAUsageError() {
        assertThat(run("seed-order")).isEqualTo(PipelineCommand.USAGE);
    }

    private int run(String... commandArgs) {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        List<String> args = new ArrayList<>(List.of(commandArgs));
        args.add("--spring.datasource.url=" + pg.getJdbcUrl());
        args.add("--spring.datasource.username=" + pg.getUsername());
        args.add("--spring.datasource.password=" + pg.getPassword());
        // Only when the test does not set it: Spring Boot joins a repeated option into "0,500", it does not pick one.
        if (args.stream().noneMatch(a -> a.startsWith("--seed.users="))) {
            args.add("--seed.users=500");
        }
        args.add("--seed.random-seed=7");
        return SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, args.toArray(String[]::new)));
    }

    private long count() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM refresh.order_history")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}

package com.platform1.discount.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.SeedCommand;
import com.platform1.discount.migration.seed.SeedProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The whole application, started the way a person runs it: {@code seed --seed.users=3000 --seed.as-of=...}. The
 * command runs during start-up, so the database is migrated before the context exists. ScyllaDB is unreachable on
 * purpose: a PostgreSQL-only command must not need it.
 */
@SpringBootTest(args = {"seed", "--seed.users=3000", "--seed.as-of=2026-11-01T00:00:00Z"})
class SeedApplicationIT {

    static final PostgreSQLContainer<?> POSTGRES = TestDatabase.startMigrated();

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Nothing listens here: seed must start without ScyllaDB. Without this line the test silently used the
        // laptop's Compose ScyllaDB on localhost:9042 and passed there, while it failed on GitHub's runner.
        registry.add("spring.cassandra.contact-points", () -> "127.0.0.1:1");
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @Autowired
    CommandRunner runner;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    @Test
    void theSeedCommandRanFromTheCommandLineWithItsArguments() {
        assertThat(runner.getExitCode()).isEqualTo(ToolkitCommand.OK);
        assertThat(jdbc.sql("SELECT count(*) FROM entitlements").query(Long.class).single()).isEqualTo(3000L);
        assertThat(jdbc.sql("SELECT count(*) FROM known_users").query(Long.class).single()).isEqualTo(3000L);
        // --seed.as-of was bound: nothing is newer than it.
        assertThat(jdbc.sql("SELECT max(updated_at) <= '2026-11-01T00:00:00Z' FROM entitlements")
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    void runningItAgainIsRefusedAndBadParametersAreAUsageError() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T10:15:00Z"), ZoneOffset.UTC);
        SeedProperties again = new SeedProperties(3000, 1.0, 4.0, 0.1, 730, 1, null, false);
        SeedProperties bad = new SeedProperties(0, 1.0, 4.0, 0.1, 730, 1, null, false);

        assertThat(new SeedCommand(again, dataSource, clock).run()).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(new SeedCommand(bad, dataSource, clock).run()).isEqualTo(ToolkitCommand.USAGE);
        // Without --seed.as-of the population's "now" is the start of the current UTC day.
        assertThat(again.toParameters(clock).asOf()).isEqualTo(Instant.parse("2026-11-30T00:00:00Z"));
    }
}

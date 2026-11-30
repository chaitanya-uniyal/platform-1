package com.platform1.discount.migration.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.MigrationToolkitApplication;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.scylladb.ScyllaDBContainer;

/** The commands as a person runs them: the whole application, one command per start, exit code checked. */
class BenchCommandsIT {

    static PostgreSQLContainer<?> postgres;
    static ScyllaDBContainer scylla;

    @BeforeAll
    static void start() {
        postgres = TestDatabase.startMigrated();
        scylla = TestScylla.shared();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    static int run(String... commandAndArgs) {
        List<String> args = new ArrayList<>(List.of(commandAndArgs));
        String cql = scylla.getContactPoint().getHostString() + ":" + scylla.getContactPoint().getPort();
        // A default the caller also passed is dropped: Spring joins duplicate options into "a,b".
        java.util.function.Predicate<String> notGiven = d -> args.stream().noneMatch(a -> a.startsWith(d.substring(0, d.indexOf('=') + 1)));
        args.addAll(java.util.stream.Stream.of(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.cassandra.contact-points=" + cql,
                "--scylla.keyspace=cmd_it",
                "--bench.keyspace=cmd_bench_it",
                "--bench.cql-contact-point=" + cql,
                "--seed.users=1000",
                "--seed.as-of=2026-11-30T00:00:00Z",
                "--bench.rate=200", "--bench.warmup=0s", "--bench.duration=1s", "--bench.workers=4")
                .filter(notGiven).toList());
        ConfigurableApplicationContext ctx = SpringApplication.run(MigrationToolkitApplication.class, args.toArray(String[]::new));
        return SpringApplication.exit(ctx);
    }

    @Test
    void migrateLoadAndBenchEveryStoreFromTheCommandLine() {
        assertThat(run("scylla-migrate")).isEqualTo(ToolkitCommand.OK);
        assertThat(run("bench-load")).isEqualTo(ToolkitCommand.OK);
        assertThat(run("seed")).isEqualTo(ToolkitCommand.OK);
        for (String store : List.of("scylla", "scylla-lwt", "postgres")) {
            assertThat(run("bench", "--bench.store=" + store)).as(store).isEqualTo(ToolkitCommand.OK);
        }
    }

    @Test
    void theBenchmarkRefusesTheMigrationsKeyspace() {
        assertThat(run("bench-load", "--bench.keyspace=cmd_it")).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(run("bench", "--bench.store=scylla-lwt", "--bench.keyspace=cmd_it")).isEqualTo(ToolkitCommand.REFUSED);
    }

    @Test
    void aRowTheServerRejectsStopsTheLoadAndSaysHowFarItGot() {
        assertThat(run("scylla-migrate")).isEqualTo(ToolkitCommand.OK);
        Instant t = Instant.parse("2026-11-30T00:00:00Z");
        List<SyntheticUser> users = List.of(
                new SyntheticUser(1, "usr-ok", 1, 0, 1, t, t),
                new SyntheticUser(2, "", 1, 0, 1, t, t));   // an empty partition key is refused by the server

        try (var session = TestScylla.session(scylla)) {
            assertThatThrownBy(() -> new BenchLoader().load(session, "cmd_it", users, 1))
                    .hasMessageContaining("bench-load failed after");
        }
    }
}

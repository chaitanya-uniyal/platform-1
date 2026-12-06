package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.MigrationToolkitApplication;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.ToolkitCommand;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.scylladb.ScyllaDBContainer;

/** seed, scylla-migrate, backfill, the checks and parity-scan as real command lines, in the order an operator runs them. */
class BackfillCommandsIT {

    static PostgreSQLContainer<?> postgres;
    static ScyllaDBContainer scylla;

    @BeforeAll
    static void start() {
        postgres = TestDatabase.startMigrated();
        scylla = TestScylla.shared();
        // V17: the gate accepts a PASS only for its keyspace; parity-scan here compares backfill_cmd_it.
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("UPDATE migration_settings SET setting_value = 'backfill_cmd_it' WHERE setting_key = 'parity-gate-keyspace'");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    static int run(String... commandAndArgs) {
        return SpringApplication.exit(start(commandAndArgs));
    }

    /** Runs the command; the context stays open so its meters can be read (close it with SpringApplication.exit). */
    static ConfigurableApplicationContext start(String... commandAndArgs) {
        List<String> args = new ArrayList<>(List.of(commandAndArgs));
        String cql = scylla.getContactPoint().getHostString() + ":" + scylla.getContactPoint().getPort();
        args.addAll(List.of(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.cassandra.contact-points=" + cql,
                "--scylla.keyspace=backfill_cmd_it",
                "--seed.users=3000", "--seed.as-of=2026-11-30T00:00:00Z",
                "--backfill.page-size=250", "--backfill.sample-share=0.2",
                "--toolkit.metrics.port=0"));                                    // never the operator's 9464
        return SpringApplication.run(MigrationToolkitApplication.class, args.toArray(String[]::new));
    }

    /**
     * Sweep after I3a (row 37): the node's commit log syncs every 10 s (system.config); a durability window no longer
     * than that is refused before anything is copied.
     */
    @Test
    void aDurabilityWindowNotLongerThanTheCommitLogSyncIsRefused() {
        assertThat(run("backfill", "--backfill.durability-window=10s")).isEqualTo(ToolkitCommand.USAGE);
        assertThat(run("backfill", "--backfill.durability-window=5s")).isEqualTo(ToolkitCommand.USAGE);
    }

    @Test
    void theOperatorSequenceCopiesVerifiesAndDetectsADifference() {
        assertThat(run("seed")).isEqualTo(ToolkitCommand.OK);
        assertThat(run("scylla-migrate")).isEqualTo(ToolkitCommand.OK);
        ConfigurableApplicationContext backfill = start("backfill");
        MeterRegistry meters = backfill.getBean(MeterRegistry.class);
        assertThat(meters.get("backfill.rows.copied").counter().count()).isEqualTo(3000);
        assertThat(meters.get("backfill.pages").counter().count()).isEqualTo(12);   // 3,000 rows / 250
        assertThat(SpringApplication.exit(backfill)).isEqualTo(ToolkitCommand.OK);
        assertThat(run("backfill")).isEqualTo(ToolkitCommand.OK);           // already DONE: nothing to do
        assertThat(run("backfill-verify")).isEqualTo(ToolkitCommand.OK);
        assertThat(run("reconcile")).isEqualTo(ToolkitCommand.OK);                // a dry run finds nothing to do
        assertThat(run("parity-scan")).isEqualTo(ToolkitCommand.OK);              // the full scan: PASS
        ConfigurableApplicationContext sample = start("parity-sample", "--parity.sample.duration=3s",
                "--parity.recheck-delay=0s");                                    // 3 rounds on equal stores
        assertThat(sample.getBean(MeterRegistry.class).get("parity.sample.keys").tag("side", "new").counter().count())
                .isEqualTo(150);
        assertThat(SpringApplication.exit(sample)).isEqualTo(ToolkitCommand.OK);

        // Corrupt 100 rows (a different tier, written with a newer timestamp). A 20% sample misses all 100 with
        // probability 0.8^100 = 2e-10; it would miss ONE corrupted row 80% of the time, which is why Phase 5 adds a
        // full scan. (15 rows here first: a 3.5% chance of a flaky test.)
        try (CqlSession session = TestScylla.session(scylla)) {
            for (int i = 1; i <= 100; i++) {
                session.execute(String.format("UPDATE backfill_cmd_it.entitlements USING TIMESTAMP 9000000000 "
                        + "SET repeat_tier = 'GOLD' WHERE user_id = 'usr-%04d'", i));
            }
        }
        assertThat(run("backfill-verify")).isEqualTo(ToolkitCommand.FAILED);
        // Same version, different tier: a conflict, which the sweep reports and never repairs.
        assertThat(run("reconcile", "--reconcile.repair=true")).isEqualTo(ToolkitCommand.FAILED);
        assertThat(run("parity-scan", "--parity.recheck-delay=0s")).isEqualTo(ToolkitCommand.FAILED);   // the gate closes
        assertThat(run("parity-sample", "--parity.sample.duration=5s", "--parity.sample.keys-per-second=2000",
                "--parity.recheck-delay=0s")).isEqualTo(ToolkitCommand.FAILED);     // 96 of 3,000: found at 2,000 keys/s
        try (CqlSession session = TestScylla.session(scylla)) {               // lose rows behind the tool's back
            session.execute("TRUNCATE backfill_cmd_it.entitlements");
        }
        assertThat(run("backfill-verify")).isEqualTo(ToolkitCommand.FAILED);  // the check notices
        assertThat(run("backfill", "--backfill.restart=true")).isEqualTo(ToolkitCommand.OK);
        assertThat(run("backfill-verify")).isEqualTo(ToolkitCommand.OK);
    }
}

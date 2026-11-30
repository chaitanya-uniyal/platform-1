package com.platform1.discount.migration.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import com.platform1.discount.migration.seed.EntitlementSeeder;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.scylladb.ScyllaDBContainer;

/** Every benchmark client against a real store: loads, reads, writes, and the LWT path's condition. */
class BenchStoresIT {

    static final String KS = "bench_it";
    static final SyntheticPopulation POP = new SyntheticPopulation(
            new PopulationParameters(2_000, 1.0, 4.0, 0.1, 730, 20261130L, Instant.parse("2026-11-30T00:00:00Z")));
    static final OpenLoopRunner.Settings SHORT = new OpenLoopRunner.Settings(500, Duration.ofMillis(200),
            Duration.ofSeconds(1), 0.8, 8, 3);

    static PostgreSQLContainer<?> postgres;
    static ScyllaDBContainer scylla;

    @BeforeAll
    static void start() {
        postgres = TestDatabase.startMigrated();
        new EntitlementSeeder(TestDatabase.dataSource(postgres)).seed(POP, false);
        scylla = TestScylla.shared();
        try (var session = TestScylla.session(scylla)) {   // the schema must exist before a client prepares statements
            new CqlMigrator(session, new ScyllaProperties(KS, 1), TestScylla.DATACENTER)
                    .migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        }
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    @Test
    void postgresClientRunsTheServiceStatementsWithoutErrors() {
        try (PostgresStoreClient client = new PostgresStoreClient(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword(), 8)) {
            OpenLoopRunner.Result r = new OpenLoopRunner().run(client, POP, new ZipfKeys(POP), SHORT);

            assertThat(r.errors()).as(r.line()).isZero();
            assertThat(r.reads().count()).isGreaterThan(300);
            assertThat(client.read(POP.userId(1))).isTrue();
        }
    }

    @Test
    void cqlLoaderAndBothWriteModesWorkAgainstScylla() {
        try (var session = TestScylla.session(scylla)) {
            assertThat(new BenchLoader().load(session, KS, POP, 64)).isEqualTo(2_000);
        }
        for (CqlStoreClient.Mode mode : CqlStoreClient.Mode.values()) {
            try (CqlStoreClient client = new CqlStoreClient("scylla-" + mode, scylla.getContactPoint(),
                    TestScylla.DATACENTER, KS, mode)) {
                OpenLoopRunner.Result r = new OpenLoopRunner().run(client, POP, new ZipfKeys(POP), SHORT);
                assertThat(r.errors()).as(r.line()).isZero();
                assertThat(client.read(POP.userId(2_000))).isTrue();
            }
        }
    }

    @Test
    void theLwtConditionRejectsAnOlderVersion() {
        try (CqlStoreClient lwt = new CqlStoreClient("lwt", scylla.getContactPoint(), TestScylla.DATACENTER, KS,
                CqlStoreClient.Mode.LWT);
             CqlStoreClient ts = new CqlStoreClient("ts", scylla.getContactPoint(), TestScylla.DATACENTER, KS,
                     CqlStoreClient.Mode.TIMESTAMP)) {
            Instant t = Instant.parse("2026-11-30T00:00:00Z");
            ts.write(new EntitlementRow("u-lwt", false, "GOLD", 10, t));
            lwt.write(new EntitlementRow("u-lwt", true, "NONE", 4, t));     // older: the condition is false, nothing changes
            lwt.write(new EntitlementRow("u-lwt", false, "SILVER", 12, t)); // newer: applied
            var row = lwt.session().execute("SELECT repeat_tier, version FROM " + KS + ".entitlements WHERE user_id = 'u-lwt'").one();
            assertThat(row.getString("repeat_tier")).isEqualTo("SILVER");
            assertThat(row.getLong("version")).isEqualTo(12L);
        }
    }
}

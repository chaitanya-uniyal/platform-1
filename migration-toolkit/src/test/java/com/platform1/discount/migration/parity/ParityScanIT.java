package com.platform1.discount.migration.parity;

import static org.assertj.core.api.Assertions.assertThat;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.seed.EntitlementSeeder;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The full scan against real PostgreSQL and ScyllaDB, with every kind of divergence injected on purpose (SYNTHETIC
 * population). Each class must be counted exactly, and a difference that settles before the recheck must not be.
 * Time is simulated: the "sleep" before the recheck is where the test lets a write in flight land.
 */
class ParityScanIT {

    static final String KS = "parity_it";
    static final int USERS = 2_000;
    static final SyntheticPopulation POP = new SyntheticPopulation(new PopulationParameters(USERS, 1.0, 4.0, 0.1, 730,
            20261130L, Instant.parse("2026-11-30T00:00:00Z")));
    static final PostgreSQLContainer<?> postgres = TestDatabase.startMigrated();
    static final DataSource source = TestDatabase.dataSource(postgres);
    static final CqlSession cql = TestScylla.session(TestScylla.shared());
    static ScyllaEntitlementStore target;

    final AtomicLong clock = new AtomicLong();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Runnable beforeRecheck = () -> { };
    int sleeps;

    @AfterAll
    static void stop() {
        cql.close();
        postgres.stop();
    }

    @BeforeEach
    void freshStores() throws Exception {
        // V17: the gate accepts a PASS only for its keyspace; this test's scans compare KS.
        execute("UPDATE migration_settings SET setting_value = '" + KS + "' WHERE setting_key = 'parity-gate-keyspace'");
        execute("TRUNCATE entitlements, known_users");
        new EntitlementSeeder(source).seed(POP, false);
        new CqlMigrator(cql, KS, 1, TestScylla.DATACENTER).migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        cql.execute("TRUNCATE " + KS + ".entitlements");
        target = new ScyllaEntitlementStore(cql, KS);
    }

    ParityScan scan(int recheckLimit) {
        ParityProperties p = new ParityProperties(300, 1_000_000, Duration.ofSeconds(10), recheckLimit, 30,
                new ParityProperties.Sample(100, Duration.ofSeconds(1), 0.5, Duration.ZERO));
        return new ParityScan(new SourcePager(source, 30), new NewStoreScanner(cql, KS),
                new ParityComparer(new OldStoreReader(source, 30), target), new RateLimiter(1_000_000), p,
                new ParityTally(meters, "parity.scan"), clock::get, nanos -> {
                    sleeps++;
                    beforeRecheck.run();
                    clock.addAndGet(nanos);
                });
    }

    void copyAllBut(Set<Integer> skip) {
        for (SyntheticUser u : POP) {
            if (!skip.contains(u.rank())) {
                target.upsert(row(u));
            }
        }
    }

    static EntitlementRow row(SyntheticUser u) {
        return new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(), u.version(), u.updatedAt());
    }

    @Test
    void equalStoresPass() {
        copyAllBut(Set.of());

        ParityScan.Report r = scan(100).run();

        assertThat(r.passed()).isTrue();
        assertThat(r.keysOld()).isEqualTo(USERS);
        assertThat(r.keysNew()).isEqualTo(USERS);
        assertThat(r.mismatchesTotal()).isZero();
        assertThat(sleeps).isZero();                                            // no suspect, no wait
        assertThat(r.line()).startsWith("RESULT parity-scan verdict=PASS keysOld=2000 keysNew=2000 mismatches=0");
    }

    @Test
    void eachVerdictIsRecordedForTheReadCutoverGate() throws Exception {
        copyAllBut(Set.of());
        ParityScan.Report pass = scan(100).run();
        ParityScan.Report fail = new ParityScan.Report(USERS, USERS - 1, "MISSING_IN_NEW=1", "MISSING_IN_NEW=1", 1, 0, 0,
                Duration.ofSeconds(90));
        ParityScanRuns runs = new ParityScanRuns(source);

        long passRun = runs.record(pass, KS);
        long failRun = runs.record(fail, KS);

        List<Map<String, Object>> rows = JdbcClient.create(source).sql("""
                        SELECT run_id, verdict, keys_old, keys_new, mismatches, keyspace, report,
                               finished_at <= now() AS finished_by_db_clock,
                               round(extract(epoch FROM finished_at - started_at)) AS seconds
                          FROM parity_scan_runs WHERE run_id IN (:a, :b) ORDER BY run_id""")
                .param("a", passRun).param("b", failRun).query().listOfRows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("verdict", "PASS").containsEntry("keys_old", (long) USERS)
                .containsEntry("mismatches", 0L).containsEntry("keyspace", KS).containsEntry("finished_by_db_clock", true);
        assertThat((String) rows.get(0).get("report")).startsWith("RESULT parity-scan verdict=PASS");
        assertThat(rows.get(1)).containsEntry("verdict", "FAIL").containsEntry("keys_new", (long) USERS - 1)
                .containsEntry("mismatches", 1L);
        assertThat(((Number) rows.get(1).get("seconds")).longValue()).isEqualTo(90L);   // started_at = finished_at - elapsed
    }

    @Test
    void countsEachClassExactlyAndIgnoresAWriteThatLandsBeforeTheRecheck() throws Exception {
        copyAllBut(Set.of(11, 12, 13));                                           // 3 missing in new
        for (int rank : new int[] {21, 22, 41}) {                                 // 3 stale in new at the first look
            execute("UPDATE entitlements SET version = version + 5 WHERE user_id = '" + POP.userId(rank) + "'");
        }
        for (int rank : new int[] {31, 32}) {                                     // 2 newer in new
            SyntheticUser u = POP.user(rank);
            target.upsert(new EntitlementRow(u.userId(), false, "GOLD", u.version() + 9, u.updatedAt()));
        }
        SyntheticUser c = POP.user(51);                                           // 1 same version, different content
        target.upsert(new EntitlementRow(c.userId(), !c.firstOrderEligible(), c.repeatTier(), c.version(), c.updatedAt()));
        Instant at = Instant.parse("2026-11-30T12:00:00Z");
        target.upsert(new EntitlementRow("stray-1", true, "NONE", 1, at));       // 2 missing in old
        target.upsert(new EntitlementRow("stray-2", false, "GOLD", 3, at));
        // Rank 41's write is in flight: it reaches ScyllaDB before the recheck (the outbox relay, in production).
        SyntheticUser late = POP.user(41);
        beforeRecheck = () -> target.upsert(new EntitlementRow(late.userId(), late.firstOrderEligible(), late.repeatTier(),
                late.version() + 5, late.updatedAt()));

        ParityScan.Report r = scan(100).run();

        assertThat(r.passed()).isFalse();
        assertThat(r.keysOld()).isEqualTo(USERS);
        assertThat(r.keysNew()).isEqualTo(USERS - 3 + 2);
        assertThat(r.suspects()).isEqualTo(
                "missing_in_new=3 stale_in_new=3 newer_in_new=2 same_version_different=1 missing_in_old=2 invalid_in_new=0");
        assertThat(r.mismatches()).isEqualTo(
                "missing_in_new=3 stale_in_new=2 newer_in_new=2 same_version_different=1 missing_in_old=2 invalid_in_new=0");
        assertThat(r.mismatchesTotal()).isEqualTo(10);
        assertThat(r.transients()).isEqualTo(1);
        assertThat(r.unchecked()).isZero();
        assertThat(sleeps).isEqualTo(1);                                          // one wait: every suspect due together
        assertThat(meters.get("parity.scan.mismatches").tag("class", "missing_in_old").tag("side", "new").counter().count()).isEqualTo(2);
        assertThat(meters.get("parity.scan.transient").tag("class", "stale_in_new").tag("side", "old").counter().count()).isEqualTo(1);
        assertThat(meters.get("parity.scan.keys").tag("side", "new").counter().count()).isEqualTo(USERS - 1);
        assertThat(meters.find("parity.scan.mismatches").tag("class", "equal").meters()).isEmpty();   // EQUAL is no class
    }

    /**
     * I2 Phase 8, drill 3: a ScyllaDB row with version 0 (a hand-typed "version - 1" on a version-1 user) made the whole
     * scan crash before it recorded a verdict. Now such rows are a class of their own, from either side of the scan.
     */
    @Test
    void rowsThatAreNotValidEntitlementsAreReportedNotFatal() {
        copyAllBut(Set.of());
        String user = POP.userId(7);
        cql.execute("UPDATE " + KS + ".entitlements SET version = 0 WHERE user_id = ?", user);   // server-clock timestamp
        cql.execute("INSERT INTO " + KS + ".entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES ('stray-invalid', false, 'PLATINUM', 3, '2026-12-02 12:00:00+0000')");      // unknown tier, only here

        ParityScan.Report r = scan(100).run();

        assertThat(r.passed()).isFalse();
        assertThat(r.mismatches()).contains("invalid_in_new=2", "missing_in_old=0");
        assertThat(meters.get("parity.scan.mismatches").tag("class", "invalid_in_new").tag("side", "old").counter().count()).isEqualTo(1);
        assertThat(meters.get("parity.scan.mismatches").tag("class", "invalid_in_new").tag("side", "new").counter().count()).isEqualTo(1);
    }

    @Test
    void suspectsBeyondTheRecheckLimitAreUncheckedAndFailTheScan() {
        copyAllBut(Set.of(1, 2, 3, 4, 5, 6, 7));                                  // 7 missing in new, room for 4

        ParityScan.Report r = scan(4).run();

        assertThat(r.mismatchesTotal()).isEqualTo(4);
        assertThat(r.unchecked()).isEqualTo(3);
        assertThat(r.passed()).isFalse();
        assertThat(meters.get("parity.scan.unchecked").counter().count()).isEqualTo(3);
    }

    @Test
    void aSuspectIsCountedUnderItsClassAtTheRecheck() {
        SyntheticUser u = userWithVersionAbove(1);
        copyAllBut(Set.of(u.rank()));                                             // missing in new at the first look...
        beforeRecheck = () -> target.upsert(new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(),
                u.version() - 1, u.updatedAt()));                                 // ...then an older copy arrives

        ParityScan.Report r = scan(100).run();

        assertThat(r.suspects()).contains("missing_in_new=1");
        assertThat(r.mismatches()).contains("missing_in_new=0", "stale_in_new=1");
        assertThat(r.transients()).isZero();
    }

    static SyntheticUser userWithVersionAbove(long v) {
        for (SyntheticUser u : POP) {
            if (u.rank() > 60 && u.version() > v) {
                return u;
            }
        }
        throw new IllegalStateException("no user with version > " + v);
    }

    static void execute(String sql) throws Exception {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}

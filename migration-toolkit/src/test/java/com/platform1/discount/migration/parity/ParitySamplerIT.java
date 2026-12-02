package com.platform1.discount.migration.parity;

import static org.assertj.core.api.Assertions.assertThat;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.seed.EntitlementSeeder;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.SplittableRandom;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.UUID;
import java.util.List;
import java.util.ArrayList;
import java.util.function.IntPredicate;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The sampling mode against real PostgreSQL and ScyllaDB (SYNTHETIC population), with simulated time: each "sleep"
 * advances the clock, so 60 rounds take a few seconds. The random points are seeded, but the data's hash order and
 * the order of the stores' answers are not part of the test, so the assertions are about what must hold for ANY sample: no false positives on equal stores, every class found from the
 * side that can see it, and nothing found that was not injected.
 */
class ParitySamplerIT {

    static final String KS = "parity_sample_it";
    static final int USERS = 5_000;
    static final SyntheticPopulation POP = new SyntheticPopulation(new PopulationParameters(USERS, 1.0, 4.0, 0.1, 730,
            20261130L, Instant.parse("2026-11-30T00:00:00Z")));
    static final PostgreSQLContainer<?> postgres = TestDatabase.startMigrated();
    static final DataSource source = TestDatabase.dataSource(postgres);
    static final CqlSession cql = TestScylla.session(TestScylla.shared());
    static ScyllaEntitlementStore target;

    final AtomicLong clock = new AtomicLong();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Runnable onSleep = () -> { };

    @AfterAll
    static void stop() {
        cql.close();
        postgres.stop();
    }

    @BeforeEach
    void freshStores() throws Exception {
        execute("TRUNCATE entitlements, known_users");
        new EntitlementSeeder(source).seed(POP, false);
        new CqlMigrator(cql, KS, 1, TestScylla.DATACENTER).migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        cql.execute("TRUNCATE " + KS + ".entitlements");
        target = new ScyllaEntitlementStore(cql, KS);
    }

    ParitySampler sampler(DataSource db, int keysPerRound, Duration duration) {
        return sampler(db, keysPerRound, duration, 0.5);
    }

    ParitySampler sampler(DataSource db, int keysPerRound, Duration duration, double newShare) {
        ParityProperties p = new ParityProperties(500, 1_000_000, Duration.ofSeconds(10), 10_000, 30,
                new ParityProperties.Sample(keysPerRound, Duration.ofSeconds(1), newShare, duration));
        OldStoreReader old = new OldStoreReader(db, 30);
        return new ParitySampler(old, new NewStoreScanner(cql, KS), new ParityComparer(old, target), p,
                new ParityTally(meters, "parity.sample"), meters, new SplittableRandom(7), clock::get, nanos -> {
                    onSleep.run();
                    clock.addAndGet(nanos);
                });
    }

    void copyWhere(IntPredicate rank) {
        for (SyntheticUser u : POP) {
            if (rank.test(u.rank())) {
                target.upsert(new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(), u.version(), u.updatedAt()));
            }
        }
    }

    @Test
    void equalStoresGiveNoMismatchAndTheGaugesMove() {
        copyWhere(r -> true);

        ParitySampler.Report r = sampler(source, 200, Duration.ofSeconds(30)).run();

        assertThat(r.rounds()).isEqualTo(30);
        assertThat(r.failedRounds()).isZero();
        assertThat(r.keysOld()).isPositive();
        assertThat(r.keysNew()).isEqualTo(30 * 100);                       // ScyllaDB side: exactly 100 per round
        assertThat(r.mismatchesTotal()).isZero();
        assertThat(r.suspects()).isEqualTo("missing_in_new=0 stale_in_new=0 newer_in_new=0 same_version_different=0 missing_in_old=0 invalid_in_new=0");
        // Rounds at 0, 1, ..., 29 s: the clock ends at 29 s with no mismatch since the start.
        assertThat(meters.get("parity.sample.clean.seconds").gauge().value()).isEqualTo(29.0);
        assertThat(meters.get("parity.sample.keys").tag("side", "new").counter().count()).isEqualTo(3000);
    }

    @Test
    void findsEachKindFromTheSideThatCanSeeItAndNothingElse() {
        copyWhere(r -> r % 10 != 0);                                       // 10% missing in new (500 users)
        for (int i = 0; i < 500; i++) {                                    // 500 missing in old
            target.upsert(new EntitlementRow("stray-" + i, false, "NONE", 1, Instant.parse("2026-11-30T12:00:00Z")));
        }

        ParitySampler.Report r = sampler(source, 200, Duration.ofSeconds(60)).run();

        assertThat(r.mismatchesTotal()).isPositive();
        // Each class is found, and only from the side that can see it.
        assertThat(count("parity.sample.mismatches", "missing_in_new", "old")).isPositive();
        assertThat(count("parity.sample.mismatches", "missing_in_new", "new")).isZero();
        assertThat(count("parity.sample.mismatches", "missing_in_old", "new")).isPositive();
        assertThat(count("parity.sample.mismatches", "missing_in_old", "old")).isZero();
        // Nothing that was not injected: stale, newer and conflicting rows do not exist here.
        assertThat(r.mismatches()).contains("stale_in_new=0", "newer_in_new=0", "same_version_different=0");
        assertThat(r.transients()).isZero();
        // About 10% of the PostgreSQL side and 500/5,000 of the ScyllaDB side are bad: wide bounds, any sample passes.
        double rate = (double) r.mismatchesTotal() / (r.keysOld() + r.keysNew());
        assertThat(rate).isBetween(0.03, 0.25);
        assertThat(meters.get("parity.sample.clean.seconds").gauge().value()).isLessThan(15.0);
    }

    @Test
    void aWriteThatLandsBeforeTheRecheckIsTransient() throws Exception {
        copyWhere(r -> true);
        execute("UPDATE entitlements SET version = version + 1 WHERE user_id <= '" + POP.userId(1_000) + "'");
        // The dual write of those 1,000 users is in flight: it reaches ScyllaDB before any recheck is due.
        onSleep = () -> {
            for (SyntheticUser u : POP) {
                if (u.userId().compareTo(POP.userId(1_000)) <= 0) {
                    target.upsert(new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(), u.version() + 1,
                            u.updatedAt()));
                }
            }
        };

        ParitySampler.Report r = sampler(source, 400, Duration.ofSeconds(1)).run();

        assertThat(r.rounds()).isEqualTo(1);
        long suspects = count("parity.sample.suspects", "stale_in_new", null);
        assertThat(suspects).isPositive();                                 // the ScyllaDB side alone draws ~40 of them
        assertThat(r.transients()).isEqualTo(suspects);
        assertThat(r.mismatchesTotal()).isZero();
    }

    @Test
    void aStoreOutageIsCountedAndTheLoopGoesOn() {
        copyWhere(r -> true);
        PGSimpleDataSource down = new PGSimpleDataSource();
        down.setUrl("jdbc:postgresql://127.0.0.1:1/none?connectTimeout=1");

        ParitySampler.Report r = sampler(down, 200, Duration.ofSeconds(61)).run();   // > 60: the log is thinned out

        assertThat(r.rounds()).isEqualTo(61);
        assertThat(r.failedRounds()).isEqualTo(61);
        assertThat(meters.get("parity.sample.errors").counter().count()).isEqualTo(61);
        assertThat(r.mismatchesTotal()).isZero();
    }

    @Test
    void stopsWhenAskedAndRechecksWhatIsWaiting() throws Exception {
        copyWhere(r -> r % 2 == 0);                                        // half missing in new: suspects every round
        ParitySampler s = sampler(source, 200, Duration.ZERO);             // no end: only a stop ends it
        onSleep = () -> {
            if (clock.get() >= Duration.ofSeconds(3).toNanos()) {
                s.requestStop();
            }
        };

        ParitySampler.Report r = s.run();

        assertThat(s.awaitFinished(Duration.ofSeconds(1))).isTrue();
        assertThat(r.rounds()).isBetween(4L, 5L);
        assertThat(meters.get("parity.sample.recheck.pending").gauge().value()).isZero();   // every suspect rechecked
        assertThat(r.mismatchesTotal() + r.unchecked()).isEqualTo(
                count("parity.sample.suspects", "missing_in_new", null) + count("parity.sample.suspects", "missing_in_old", null));
    }

    @Test
    void recentlyUpdatedRowsAreSampledAsOftenAsTheRest() throws Exception {
        copyWhere(r -> true);
        // 10% of the users get a newer version in PostgreSQL only (a lost dual write). The new row versions are
        // written to the pages with free space at the end of the table: physically clustered, as in production.
        double share = (double) update("UPDATE entitlements SET version = version + 1 WHERE abs(hashtext(user_id)) % 10 = 0") / USERS;

        ParitySampler.Report r = sampler(source, 100, Duration.ofSeconds(60), 0.0).run();   // PostgreSQL side only

        assertThat(r.keysNew()).isZero();
        assertThat(r.keysOld()).isEqualTo(6_000);                          // exactly n per round, whatever the pages
        double rate = (double) r.mismatchesTotal() / r.keysOld();
        assertThat(share).isBetween(0.08, 0.12);
        assertThat(rate).isBetween(share - 0.03, share + 0.03);            // 6,000 keys: one standard error is ~0.004
    }

    @Test
    void theHashOrderedSampleWrapsAroundAndRepeatsNothing() {
        OldStoreReader old = new OldStoreReader(source, 30);

        assertThat(old.sample(Long.MAX_VALUE, 50)).hasSize(50).extracting(EntitlementRow::userId).doesNotHaveDuplicates();
        assertThat(old.sample(Long.MIN_VALUE, 50)).hasSize(50);
        assertThat(old.sample(0, USERS + 10)).hasSize(USERS).extracting(EntitlementRow::userId).doesNotHaveDuplicates();
    }

    @Test
    void aRecheckThatFailsCountsItsSuspectsAsUnchecked() {
        copyWhere(r -> r % 2 == 0);                                        // half missing in new: suspects at once
        AtomicBoolean down = new AtomicBoolean();
        onSleep = () -> down.set(true);                                    // PostgreSQL goes away after round 1
        ParitySampler s = sampler(failing(source, down), 200, Duration.ofSeconds(1));

        ParitySampler.Report r = s.run();

        long suspects = count("parity.sample.suspects", "missing_in_new", null);
        assertThat(suspects).isPositive();
        assertThat(r.unchecked()).isEqualTo(suspects);                     // every suspect accounted for
        assertThat(r.mismatchesTotal()).isZero();
        assertThat(r.failedRounds()).isPositive();
    }

    /** I2 Phase 8: a ScyllaDB row that is not a valid entitlement is a confirmed mismatch, not a failed round. */
    @Test
    void anInvalidRowInScyllaIsAMismatchNotAFailedRound() {
        copyWhere(r -> true);
        cql.execute("UPDATE " + KS + ".entitlements SET repeat_tier = 'PLATINUM' WHERE user_id = ?", POP.userId(3));

        ParitySampler.Report r = sampler(source, 5_000, Duration.ofSeconds(30), 1.0).run();   // every key from ScyllaDB, every round

        assertThat(r.failedRounds()).isZero();
        assertThat(r.mismatches()).contains("invalid_in_new=");
        assertThat(meters.get("parity.sample.mismatches").tag("class", "invalid_in_new").tag("side", "new").counter().count())
                .isPositive();
    }

    @Test
    void theScyllaSampleWrapsAroundAndTheScanHandsOverEveryRow() {
        copyWhere(r -> true);
        NewStoreScanner scanner = new NewStoreScanner(cql, KS);

        assertThat(scanner.sample(Long.MAX_VALUE, 50, k -> { })).hasSize(50).extracting(EntitlementRow::userId).doesNotHaveDuplicates();
        assertThat(scanner.sample(0, USERS + 10, k -> { })).hasSize(USERS);
        AtomicLong rows = new AtomicLong();
        AtomicLong pages = new AtomicLong();
        scanner.scan(500, page -> {                                        // 5,000 rows: exactly 10 full pages
            rows.addAndGet(page.size());
            pages.incrementAndGet();
        }, k -> { });
        assertThat(rows.get()).isEqualTo(USERS);
        assertThat(pages.get()).isEqualTo(10);

        // A row that is not a valid entitlement (I2 Phase 8) is handed over by key, not mapped (which would throw).
        String bad = "invalid-" + UUID.randomUUID();
        cql.execute("INSERT INTO " + KS + ".entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES (?, false, 'NONE', 0, '2026-12-02 12:00:00+0000') USING TIMESTAMP 1", bad);
        List<String> invalid = new ArrayList<>();
        scanner.scan(500, page -> { }, invalid::add);
        assertThat(invalid).containsExactly(bad);
        invalid.clear();
        assertThat(scanner.sample(0, USERS + 10, invalid::add)).hasSize(USERS);
        assertThat(invalid).containsExactly(bad);
        cql.execute("DELETE FROM " + KS + ".entitlements USING TIMESTAMP 2 WHERE user_id = ?", bad);
    }

    /** A DataSource that refuses connections while {@code down} is set. */
    static DataSource failing(DataSource real, AtomicBoolean down) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if (down.get() && method.getName().equals("getConnection")) {
                        throw new SQLException("PostgreSQL is down (test)");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    long count(String name, String cls, String side) {
        var search = meters.find(name).tag("class", cls);
        if (side != null) {
            search = search.tag("side", side);
        }
        return (long) search.counters().stream().mapToDouble(c -> c.count()).sum();
    }

    static int update(String sql) throws SQLException {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            return s.executeUpdate(sql);
        }
    }

    static void execute(String sql) throws SQLException {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}

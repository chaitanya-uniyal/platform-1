package com.platform1.discount.migration.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.parity.OldStoreReader;
import com.platform1.discount.migration.parity.ParityComparer;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.seed.EntitlementSeeder;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/** Every kind of divergence, injected on purpose; the sweep must count each exactly and repair all but conflicts. */
class ReconcileIT {

    static final String KS = "reconcile_it";
    static final int USERS = 2_000;
    static final SyntheticPopulation POP = new SyntheticPopulation(new PopulationParameters(USERS, 1.0, 4.0, 0.1, 730,
            20261130L, Instant.parse("2026-11-30T00:00:00Z")));
    static final PostgreSQLContainer<?> postgres = TestDatabase.startMigrated();
    static final DataSource source = TestDatabase.dataSource(postgres);
    static final CqlSession cql = TestScylla.session(TestScylla.shared());
    static ScyllaEntitlementStore target;

    @AfterAll
    static void stop() {
        cql.close();
        postgres.stop();
    }

    /** Both directions allowed (DUAL_NEW_PRIMARY): every repairable difference is repaired. */
    ReconcileJob job() {
        return job("DUAL_NEW_PRIMARY");
    }

    ReconcileJob job(String strategy) {
        return new ReconcileJob(new SourcePager(source, 30), new ParityComparer(new OldStoreReader(source, 30), target), source,
                target, new RateLimiter(1_000_000), 250, ReconcileJob.Directions.forStrategy(strategy));
    }

    @BeforeEach
    void freshStores() throws Exception {
        execute("TRUNCATE entitlements, known_users");
        new EntitlementSeeder(source).seed(POP, false);
        new CqlMigrator(cql, KS, 1, TestScylla.DATACENTER).migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        cql.execute("TRUNCATE " + KS + ".entitlements");
        target = new ScyllaEntitlementStore(cql, KS);
    }

    /** Copies everything except {@code skip}: those are "missing in new", honestly (never written, nothing to shadow). */
    void copyAllBut(Set<Integer> skip) {
        for (SyntheticUser u : POP) {
            if (!skip.contains(u.rank())) {
                target.upsert(new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(), u.version(), u.updatedAt()));
            }
        }
    }

    @Test
    void findsEachKindOfDivergenceExactlyAndRepairsAllButConflicts() throws Exception {
        copyAllBut(Set.of(11, 12, 13));                                           // 3 missing in new
        for (int rank : new int[] {21, 22}) {                                     // 2 stale in new: PostgreSQL moved on
            execute("UPDATE entitlements SET version = version + 5 WHERE user_id = '" + POP.userId(rank) + "'");
        }
        for (int rank : new int[] {31, 32}) {                                     // 2 newer in new: ScyllaDB moved on
            SyntheticUser u = POP.user(rank);
            target.upsert(new EntitlementRow(u.userId(), false, "GOLD", u.version() + 9, u.updatedAt()));
        }
        SyntheticUser c = bronzeUser();                                           // 1 conflict: same version, other tier
        target.upsert(new EntitlementRow(c.userId(), c.firstOrderEligible(), "SILVER", c.version(), c.updatedAt()));

        ReconcileJob.Report dry = job().run(true);
        assertThat(dry.scanned()).isEqualTo(USERS);
        assertThat(dry.count(Difference.MISSING_IN_NEW)).isEqualTo(3);
        assertThat(dry.count(Difference.STALE_IN_NEW)).isEqualTo(2);
        assertThat(dry.count(Difference.NEWER_IN_NEW)).isEqualTo(2);
        assertThat(dry.count(Difference.SAME_VERSION_DIFFERENT)).isEqualTo(1);
        assertThat(dry.count(Difference.EQUAL)).isEqualTo(USERS - 8);
        assertThat(target.find(POP.userId(11))).isEmpty();                        // a dry run changes nothing

        ReconcileJob.Report repair = job().run(false);
        assertThat(repair.repairedNew()).isEqualTo(5);
        assertThat(repair.repairedOld()).isEqualTo(2);

        ReconcileJob.Report after = job().run(true);
        assertThat(after.count(Difference.EQUAL)).isEqualTo(USERS - 1);
        assertThat(after.count(Difference.SAME_VERSION_DIFFERENT)).isEqualTo(1);  // left for a person
        assertThat(target.find(POP.userId(21)).orElseThrow().version()).isEqualTo(POP.user(21).version() + 5);
        assertThat(versionInPostgres(POP.userId(31))).isEqualTo(POP.user(31).version() + 9);
        assertThat(after.line()).contains("missingInNew=0", "sameVersionDifferent=1");
    }

    /**
     * I2 Phase 8, drill 3: a ScyllaDB version raised by hand was copied into PostgreSQL by the old "higher version wins"
     * sweep. While PostgreSQL is the source of truth, nothing legitimate writes ScyllaDB first: such a row is reported.
     */
    @Test
    void whilePostgresIsTheSourceOfTruthANewerScyllaRowIsReportedNotCopied() throws Exception {
        copyAllBut(Set.of(11));                                                  // 1 missing in new: repaired
        SyntheticUser u = POP.user(31);
        target.upsert(new EntitlementRow(u.userId(), false, "GOLD", u.version() + 1000, u.updatedAt()));   // ahead

        ReconcileJob.Report r = job("DUAL_OLD_PRIMARY").run(false);

        assertThat(r.repairedNew()).isEqualTo(1);
        assertThat(r.repairedOld()).isZero();
        assertThat(r.notRepaired()).isEqualTo(1);
        assertThat(versionInPostgres(u.userId())).isEqualTo(u.version());          // the source of truth is untouched
        assertThat(r.line()).contains("notRepaired=1", "strategy=DUAL_OLD_PRIMARY");

        execute("UPDATE entitlements SET version = version + 5 WHERE user_id = '" + POP.userId(12) + "'");   // stale in new
        ReconcileJob.Report newOnly = job("NEW_ONLY").run(false);                  // PostgreSQL is not maintained any more
        assertThat(newOnly.count(Difference.STALE_IN_NEW)).isEqualTo(1);
        assertThat(newOnly.repairedNew() + newOnly.repairedOld()).isZero();
        assertThat(newOnly.notRepaired()).isEqualTo(2);

        // The command reads the strategy from discount-service's row (OLD_ONLY here) and applies the override.
        assertThat(new ReconcileCommand(null, null, source, null, false, false).directions())
                .isEqualTo(new ReconcileJob.Directions(true, false, "OLD_ONLY"));
        assertThat(new ReconcileCommand(null, null, source, null, false, true).directions().toOld()).isTrue();
        assertThatThrownBy(() -> ReconcileJob.Directions.forStrategy("BOTH")).hasMessageContaining("unknown write strategy");

        ReconcileJob overridden = new ReconcileJob(new SourcePager(source, 30), new ParityComparer(new OldStoreReader(source, 30),
                target), source, target, new RateLimiter(1_000_000), 250,
                ReconcileJob.Directions.forStrategy("DUAL_OLD_PRIMARY").allowingToOld());   // a person checked the row
        assertThat(overridden.run(false).repairedOld()).isEqualTo(1);
        assertThat(versionInPostgres(u.userId())).isEqualTo(u.version() + 1000);
    }

    /** I2 Phase 8, drill 3: one row with version 0 in ScyllaDB stopped the old sweep half-way (after it had repaired). */
    @Test
    void aRowThatIsNotAValidEntitlementIsReportedAndTheSweepGoesOn() throws Exception {
        copyAllBut(Set.of());
        cql.execute("UPDATE " + KS + ".entitlements SET version = 0 WHERE user_id = ?", POP.userId(5));

        ReconcileJob.Report r = job("DUAL_OLD_PRIMARY").run(false);

        assertThat(r.scanned()).isEqualTo(USERS);
        assertThat(r.count(Difference.INVALID_IN_NEW)).isEqualTo(1);
        assertThat(r.notRepaired()).isEqualTo(1);
        assertThat(r.line()).contains("invalidInNew=1");
    }

    @Test
    void aPlainDeleteInScyllaHidesTheRowFromEveryRepair() throws Exception {
        copyAllBut(Set.of());
        String user = POP.userId(5);
        // "Fixing" a row by deleting it without USING TIMESTAMP: the tombstone gets the server clock (~1.7e15 us),
        // higher than any version, so every later versioned write of this row is shadowed.
        cql.execute("DELETE FROM " + KS + ".entitlements WHERE user_id = ?", user);

        ReconcileJob.Report repair = job().run(false);                             // tries to repair it...

        assertThat(target.find(user)).isEmpty();                                   // ...and cannot
        assertThat(repair.repairedNew()).isZero();                                 // and says so (re-read)
        assertThat(repair.unrepairable()).isEqualTo(1);
        assertThat(job().run(true).count(Difference.MISSING_IN_NEW)).isEqualTo(1);
    }

    static SyntheticUser bronzeUser() {
        for (SyntheticUser u : POP) {
            if (u.rank() > 100 && "BRONZE".equals(u.repeatTier())) {
                return u;     // "SILVER" > "BRONZE": with equal timestamps the merged cell is SILVER (Phase 2, rule 2)
            }
        }
        throw new IllegalStateException("no BRONZE user");
    }

    static long versionInPostgres(String user) throws Exception {
        try (Connection c = source.getConnection(); Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT version FROM entitlements WHERE user_id = '" + user + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static void execute(String sql) throws Exception {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}

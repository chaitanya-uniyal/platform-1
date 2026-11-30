package com.platform1.discount.migration.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.TestDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

class EntitlementSeederIT {

    static final Instant AS_OF = Instant.parse("2026-11-30T00:00:00Z");
    static final int USERS = 20_000;

    static PostgreSQLContainer<?> postgres;
    static DataSource dataSource;

    @BeforeAll
    static void start() {
        postgres = TestDatabase.startMigrated();
        dataSource = TestDatabase.dataSource(postgres);
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    @BeforeEach
    void emptyTables() throws SQLException {
        execute("TRUNCATE entitlements, known_users");
    }

    static SyntheticPopulation population(long seed) {
        return new SyntheticPopulation(new PopulationParameters(USERS, 1.0, 4.0, 0.10, 730, seed, AS_OF));
    }

    @Test
    void everyRowIsExactlyWhatTheModelSays() throws SQLException {
        SyntheticPopulation pop = population(1);

        SeedReport report = new EntitlementSeeder(dataSource).seed(pop, false);

        assertThat(report.entitlements()).isEqualTo(USERS);
        assertThat(report.knownUsers()).isEqualTo(USERS);
        assertThat(report.deletedEntitlements()).isZero();
        assertMatches(pop);
    }

    @Test
    void anExistingPopulationIsRefusedWithoutReplaceAndLeftUntouched() throws SQLException {
        new EntitlementSeeder(dataSource).seed(population(1), false);

        assertThatThrownBy(() -> new EntitlementSeeder(dataSource).seed(population(2), false))
                .isInstanceOf(SeedRefusedException.class)
                .hasMessageContaining("--seed.replace=true");

        assertMatches(population(1));
    }

    @Test
    void replaceSwapsThePopulationAndNeverTouchesOtherUsers() throws SQLException {
        execute("INSERT INTO entitlements VALUES ('lt-1', false, 'GOLD', 11, now()), ('u1', true, 'NONE', 1, now())");
        execute("INSERT INTO known_users (user_id) VALUES ('lt-1'), ('u1')");
        new EntitlementSeeder(dataSource).seed(population(1), false);

        SeedReport report = new EntitlementSeeder(dataSource).seed(population(2), true);

        assertThat(report.deletedEntitlements()).isEqualTo(USERS);
        assertMatches(population(2));
        assertThat(count("SELECT count(*) FROM entitlements WHERE user_id IN ('lt-1', 'u1')")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM known_users WHERE user_id IN ('lt-1', 'u1')")).isEqualTo(2);
    }

    @Test
    void replacingAnAllSyntheticPopulationTruncatesSoTheTableDoesNotGrow() throws SQLException {
        new EntitlementSeeder(dataSource).seed(population(1), false);
        long before = count("SELECT pg_relation_size('entitlements')");

        SeedReport report = new EntitlementSeeder(dataSource).seed(population(2), true);

        assertThat(report.deletedEntitlements()).isEqualTo(USERS);
        assertMatches(population(2));
        // A DELETE would leave the old rows' space behind: about twice the size until VACUUM FULL.
        assertThat(count("SELECT pg_relation_size('entitlements')")).isLessThan(before * 3 / 2);
    }

    @Test
    void aFailurePartWayRollsBackEverythingIncludingTheDelete() throws SQLException {
        new EntitlementSeeder(dataSource).seed(population(1), false);
        Iterable<SyntheticUser> breaksAfter5000 = () -> new Iterator<>() {
            private final Iterator<SyntheticUser> delegate = population(2).iterator();
            private int served;

            @Override
            public boolean hasNext() {
                return delegate.hasNext();
            }

            @Override
            public SyntheticUser next() {
                if (++served > 5_000) {
                    throw new IllegalStateException("generator died");
                }
                return delegate.next();
            }
        };

        assertThatThrownBy(() -> new EntitlementSeeder(dataSource).seed(breaksAfter5000, true))
                .hasMessage("generator died");

        assertMatches(population(1));
    }

    @Test
    void aDatabaseRejectionRollsBackAndSaysSo() throws SQLException {
        // Two users with the same key: the primary key rejects the COPY at the second one.
        SyntheticUser u = population(1).user(1);
        Iterable<SyntheticUser> duplicate = java.util.List.of(u, u);

        assertThatThrownBy(() -> new EntitlementSeeder(dataSource).seed(duplicate, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rolled back")
                .hasMessageContaining("duplicate key");

        assertThat(count("SELECT count(*) FROM entitlements")).isZero();
    }

    @Test
    void aSecondConcurrentSeedIsRefused() throws SQLException {
        try (Connection holder = dataSource.getConnection(); Statement s = holder.createStatement()) {
            s.execute("SELECT pg_advisory_lock(" + EntitlementSeeder.LOCK_KEY + ")");

            assertThatThrownBy(() -> new EntitlementSeeder(dataSource).seed(population(1), false))
                    .isInstanceOf(SeedRefusedException.class)
                    .hasMessageContaining("another seed");
        }
        assertThat(count("SELECT count(*) FROM entitlements")).isZero();
    }

    @Test
    void aDatabaseWithoutTheSchemaIsRefusedWithTheFix() throws SQLException {
        execute("DROP DATABASE IF EXISTS unmigrated");
        execute("CREATE DATABASE unmigrated");
        DataSource unmigrated = TestDatabase.dataSource(postgres.getJdbcUrl().replace("/test", "/unmigrated"), postgres);

        assertThatThrownBy(() -> new EntitlementSeeder(unmigrated).seed(population(1), false))
                .isInstanceOf(SeedRefusedException.class)
                .hasMessageContaining("start it once");
    }

    @Test
    void theSkewIsVisibleInTheDatabase() throws SQLException {
        new EntitlementSeeder(dataSource).seed(population(1), false);
        // The 1% of users with the most writes hold far more than 1% of all writes (version = state changes).
        long top = count("SELECT sum(version) FROM (SELECT version FROM entitlements ORDER BY version DESC LIMIT 200) t");
        long all = count("SELECT sum(version) FROM entitlements");
        assertThat((double) top / all).isGreaterThan(0.40);
        assertThat(count("SELECT count(DISTINCT repeat_tier) FROM entitlements")).isEqualTo(4);
    }

    private static void assertMatches(SyntheticPopulation pop) throws SQLException {
        Map<String, String> entitlements = new HashMap<>();
        Map<String, Instant> registered = new HashMap<>();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT user_id, first_order_eligible, repeat_tier, version, updated_at "
                    + "FROM entitlements WHERE user_id LIKE 'usr-%'")) {
                while (rs.next()) {
                    entitlements.put(rs.getString(1), rs.getBoolean(2) + "|" + rs.getString(3) + "|" + rs.getLong(4)
                            + "|" + rs.getObject(5, OffsetDateTime.class).toInstant());
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT user_id, created_at FROM known_users WHERE user_id LIKE 'usr-%'")) {
                while (rs.next()) {
                    registered.put(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant());
                }
            }
        }
        assertThat(entitlements).hasSize(pop.size());
        assertThat(registered).hasSize(pop.size());
        for (SyntheticUser u : pop) {
            assertThat(entitlements.get(u.userId())).as(u.userId()).isEqualTo(
                    u.firstOrderEligible() + "|" + u.repeatTier() + "|" + u.version() + "|" + u.updatedAt());
            assertThat(registered.get(u.userId())).as(u.userId()).isEqualTo(u.registeredAt());
        }
    }

    private static long count(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(sql);
             ResultSet rs = s.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}

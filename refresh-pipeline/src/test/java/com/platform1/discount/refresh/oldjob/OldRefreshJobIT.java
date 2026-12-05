package com.platform1.discount.refresh.oldjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.orders.OrderHistorySeeder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OldRefreshJobIT {

    private static final Instant AS_OF = Instant.parse("2026-11-30T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");
    private static final SyntheticPopulation POPULATION =
            new SyntheticPopulation(new PopulationParameters(2_000, 1.0, 4.0, 0.10, 730, 11L, AS_OF));
    private static final OldJobProperties PROPERTIES = new OldJobProperties(100, 500, 1_000);

    private final DataSource dataSource = TestDatabase.dataSource();

    /** known_users, the order history and the entitlements the toolkit's seed would have written, write strategy OLD_ONLY. */
    @BeforeEach
    void seededPopulation() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            // Strategy first: V14 refuses to truncate entitlements while PostgreSQL is still written under a dual strategy.
            s.execute("UPDATE migration_settings SET setting_value = 'OLD_ONLY' WHERE setting_key = 'entitlement-write-strategy'");
            s.execute("TRUNCATE refresh.order_history, known_users, entitlements");
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement k = c.prepareStatement("INSERT INTO known_users (user_id, created_at) VALUES (?, ?)");
             PreparedStatement e = c.prepareStatement("INSERT INTO entitlements VALUES (?, ?, ?, ?, ?)")) {
            for (SyntheticUser u : POPULATION) {
                k.setString(1, u.userId());
                k.setTimestamp(2, Timestamp.from(u.registeredAt()));
                k.addBatch();
                e.setString(1, u.userId());
                e.setBoolean(2, u.firstOrderEligible());
                e.setString(3, u.repeatTier());
                e.setLong(4, u.version());
                e.setTimestamp(5, Timestamp.from(u.updatedAt()));
                e.addBatch();
            }
            k.executeBatch();
            e.executeBatch();
        }
        new OrderHistorySeeder(dataSource).seed(POPULATION, false);
    }

    @Test
    void reproducesEverySeededEntitlementFromTheHistory() throws SQLException {
        OldJobReport report = job(Clock.fixed(NOW, ZoneOffset.UTC)).run();

        long orders = 0;
        for (SyntheticUser u : POPULATION) {
            orders += u.ordersPlaced();
            assertThat(row(u.userId())).isEqualTo(u.firstOrderEligible() + "," + u.repeatTier() + "," + u.version());
        }
        assertThat(report.users()).isEqualTo(2_000);
        assertThat(report.orders()).isEqualTo(orders);
        assertThat(report.written()).isEqualTo(2_000);
        assertThat(report.skippedNewer()).isZero();
        assertThat(count("SELECT count(*) FROM entitlements WHERE updated_at = '2026-12-05T00:00:00Z'")).isEqualTo(2_000);
    }

    @Test
    void aNewerStoredRowIsKeptAndOlderMissingOrWrongRowsAreRepaired() throws SQLException {
        SyntheticUser newer = POPULATION.user(1);
        SyntheticUser missing = POPULATION.user(2);
        SyntheticUser older = POPULATION.user(3);
        SyntheticUser wrong = POPULATION.user(4);
        execute("UPDATE entitlements SET version = version + 10, repeat_tier = 'NONE' WHERE user_id = '" + newer.userId() + "'");
        execute("DELETE FROM entitlements WHERE user_id = '" + missing.userId() + "'");
        execute("UPDATE entitlements SET version = version - 1, repeat_tier = 'NONE' WHERE user_id = '" + older.userId() + "'");
        execute("UPDATE entitlements SET repeat_tier = 'NONE' WHERE user_id = '" + wrong.userId() + "'");

        OldJobReport report = job(Clock.fixed(NOW, ZoneOffset.UTC)).run();

        assertThat(report.skippedNewer()).isEqualTo(1);
        assertThat(report.written()).isEqualTo(1_999);
        assertThat(row(newer.userId())).isEqualTo(newer.firstOrderEligible() + ",NONE," + (newer.version() + 10));
        for (SyntheticUser u : new SyntheticUser[] {missing, older, wrong}) {
            assertThat(row(u.userId())).as(u.userId())
                    .isEqualTo(u.firstOrderEligible() + "," + u.repeatTier() + "," + u.version());
        }
    }

    /** No checkpoint: the second run does all the work again, and (idempotent content) ends in the same rows. */
    @Test
    void aSecondRunStartsAgainFromTheFirstUserAndEndsInTheSameRows() throws SQLException {
        OldJobReport first = job(Clock.fixed(NOW, ZoneOffset.UTC)).run();
        OldJobReport second = job(Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC)).run();

        assertThat(second.users()).isEqualTo(first.users());
        assertThat(second.orders()).isEqualTo(first.orders());
        assertThat(second.written()).isEqualTo(2_000);
        for (SyntheticUser u : POPULATION) {
            assertThat(row(u.userId())).isEqualTo(u.firstOrderEligible() + "," + u.repeatTier() + "," + u.version());
        }
    }

    @Test
    void anythingButOldOnlyIsRefusedBeforeAnyWrite() throws SQLException {
        execute("UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' WHERE setting_key = 'entitlement-write-strategy'");

        assertThatThrownBy(() -> job(Clock.fixed(NOW, ZoneOffset.UTC)).run())
                .isInstanceOf(OldJobRefusedException.class).hasMessageContaining("DUAL_OLD_PRIMARY");
        assertThat(count("SELECT count(*) FROM entitlements WHERE updated_at = '2026-12-05T00:00:00Z'")).isZero();
    }

    /** A switch mid-run: the batch being built when it happened is not written, the batches before it stay. */
    @Test
    void aStrategySwitchMidRunStopsTheJobAtTheNextBatch() throws SQLException {
        Clock switchingAtRow500 = new Clock() {
            private int calls;

            @Override
            public Instant instant() {
                if (++calls == 500) {
                    try {
                        execute("UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' "
                                + "WHERE setting_key = 'entitlement-write-strategy'");
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return NOW;
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };

        assertThatThrownBy(() -> job(switchingAtRow500).run())
                .isInstanceOf(OldJobRefusedException.class).hasMessageContaining("400 rows were written before this batch");
        assertThat(count("SELECT count(*) FROM entitlements WHERE updated_at = '2026-12-05T00:00:00Z'")).isEqualTo(400);
    }

    @Test
    void aSecondRunAtTheSameTimeIsRefused() throws SQLException {
        try (Connection holder = dataSource.getConnection();
             PreparedStatement s = holder.prepareStatement("SELECT pg_advisory_lock(?)")) {
            s.setLong(1, OldRefreshJob.LOCK_KEY);
            s.execute();
            assertThatThrownBy(() -> job(Clock.fixed(NOW, ZoneOffset.UTC)).run())
                    .isInstanceOf(OldJobRefusedException.class).hasMessageContaining("another old-job run");
        }
        assertThat(job(Clock.fixed(NOW, ZoneOffset.UTC)).run().users()).isEqualTo(2_000);   // released with the session
    }

    private OldRefreshJob job(Clock clock) {
        return new OldRefreshJob(dataSource, PROPERTIES, clock);
    }

    private String row(String userId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement s = c.prepareStatement(
                     "SELECT first_order_eligible, repeat_tier, version FROM entitlements WHERE user_id = ?")) {
            s.setString(1, userId);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? rs.getBoolean(1) + "," + rs.getString(2) + "," + rs.getLong(3) : null;
            }
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}

package com.platform1.discount.refresh;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.orders.OrderHistorySeeder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import javax.sql.DataSource;

/**
 * A small SYNTHETIC population in the test database, as the live stack has it: known_users and the entitlements the
 * toolkit's seed writes, the order history seed-orders writes, write strategy OLD_ONLY, no plans or cost models.
 */
public final class TestPopulation {

    private TestPopulation() {
    }

    public static SyntheticPopulation of(int users, long seed) {
        return new SyntheticPopulation(new PopulationParameters(users, 1.0, 4.0, 0.10, 730, seed,
                Instant.parse("2026-11-30T00:00:00Z")));
    }

    public static void seed(DataSource dataSource, SyntheticPopulation population) throws SQLException {
        seed(dataSource, population, true);
    }

    /**
     * @param withEntitlements false: no entitlement rows, so every write of a refresh is an insert (since Phase 5 a
     *                         refresh writes only what it changes, and the seeded rows already equal the history)
     */
    public static void seed(DataSource dataSource, SyntheticPopulation population, boolean withEntitlements)
            throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            // Strategy first: V14 refuses to truncate entitlements while PostgreSQL is still written under a dual strategy.
            s.execute("UPDATE migration_settings SET setting_value = 'OLD_ONLY' WHERE setting_key = 'entitlement-write-strategy'");
            s.execute("TRUNCATE refresh.dry_run_samples, refresh.shards, refresh.cycles, refresh.cost_models, "
                    + "refresh.order_history, "
                    + "known_users, entitlements");
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement k = c.prepareStatement("INSERT INTO known_users (user_id, created_at) VALUES (?, ?)");
             PreparedStatement e = c.prepareStatement("INSERT INTO entitlements VALUES (?, ?, ?, ?, ?)")) {
            for (SyntheticUser u : population) {
                k.setString(1, u.userId());
                k.setTimestamp(2, Timestamp.from(u.registeredAt()));
                k.addBatch();
                if (!withEntitlements) {
                    continue;
                }
                e.setString(1, u.userId());
                e.setBoolean(2, u.firstOrderEligible());
                e.setString(3, u.repeatTier());
                e.setLong(4, u.version());
                e.setTimestamp(5, Timestamp.from(u.updatedAt()));
                e.addBatch();
            }
            k.executeBatch();
            if (withEntitlements) {
                e.executeBatch();
            }
        }
        new OrderHistorySeeder(dataSource).seed(population, false);
    }

    public static void execute(DataSource dataSource, String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    public static long count(DataSource dataSource, String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             var rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}

package com.platform1.discount.migration.bench;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;

/**
 * PostgreSQL, the incumbent, with exactly the two statements discount-service runs (EntitlementRepository): the point
 * read and the upsert guarded by {@code WHERE entitlements.version < EXCLUDED.version}.
 */
public final class PostgresStoreClient implements StoreClient {

    static final String READ = "SELECT user_id, first_order_eligible, repeat_tier, version, updated_at "
            + "FROM entitlements WHERE user_id = ?";
    static final String UPSERT_IF_NEWER = """
            INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE
               SET first_order_eligible = EXCLUDED.first_order_eligible,
                   repeat_tier          = EXCLUDED.repeat_tier,
                   version              = EXCLUDED.version,
                   updated_at           = EXCLUDED.updated_at
             WHERE entitlements.version < EXCLUDED.version
            """;

    private final HikariDataSource pool;

    /** @param connections pool size; equal to the worker count, so no worker waits for a connection */
    public PostgresStoreClient(String jdbcUrl, String user, String password, int connections) {
        pool = new HikariDataSource();
        pool.setJdbcUrl(jdbcUrl);
        pool.setUsername(user);
        pool.setPassword(password);
        pool.setMaximumPoolSize(connections);
        pool.setMinimumIdle(connections);
        pool.setConnectionTimeout(2_000);
        pool.addDataSourceProperty("socketTimeout", "10");
        pool.setPoolName("bench-postgres");
    }

    @Override
    public boolean read(String userId) {
        try (Connection c = pool.getConnection(); PreparedStatement s = c.prepareStatement(READ)) {
            s.setString(1, userId);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public void write(EntitlementRow row) {
        try (Connection c = pool.getConnection(); PreparedStatement s = c.prepareStatement(UPSERT_IF_NEWER)) {
            s.setString(1, row.userId());
            s.setBoolean(2, row.firstOrderEligible());
            s.setString(3, row.repeatTier());
            s.setLong(4, row.version());
            s.setTimestamp(5, Timestamp.from(row.updatedAt()));
            s.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public String name() {
        return "postgres";
    }

    @Override
    public void close() {
        pool.close();
    }
}

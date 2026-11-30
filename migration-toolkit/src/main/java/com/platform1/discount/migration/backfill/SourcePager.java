package com.platform1.discount.migration.backfill;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * Reads the PostgreSQL entitlements in primary-key order, one bounded page at a time (keyset pagination):
 * {@code WHERE user_id > :lastKey ORDER BY user_id LIMIT :n}. Each page is one short query on the primary-key index:
 * no unbounded {@code SELECT *}, no OFFSET (which rereads every skipped row), no long transaction holding a snapshot
 * (which would stop VACUUM on a busy table). The database does both the ordering and the comparison, so the key order
 * is the collation's (en_US.utf8 here, not byte order) and Java never compares keys.
 *
 * <p>Rows that change during the backfill are read in whatever version is current when their page is read; rows
 * inserted behind the cursor are not read at all. The dual writes (Phase 4) and the parity checker (Phase 5) cover both.
 */
public final class SourcePager {

    static final String PAGE = "SELECT user_id, first_order_eligible, repeat_tier, version, updated_at "
            + "FROM entitlements WHERE user_id > ? ORDER BY user_id LIMIT ?";
    /** Sorts before every key in any collation. */
    public static final String START = "";

    private final DataSource dataSource;
    private final int queryTimeoutSeconds;

    public SourcePager(DataSource dataSource, int queryTimeoutSeconds) {
        this.dataSource = dataSource;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    /** The current row of a result with the five entitlement columns in table order. */
    public static EntitlementRow map(ResultSet rs) throws SQLException {
        return new EntitlementRow(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4),
                rs.getObject(5, OffsetDateTime.class).toInstant());
    }

    public List<EntitlementRow> page(String afterKey, int limit) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(PAGE)) {
            s.setQueryTimeout(queryTimeoutSeconds);
            s.setString(1, afterKey);
            s.setInt(2, limit);
            List<EntitlementRow> rows = new ArrayList<>(limit);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    rows.add(map(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("reading the page after '" + afterKey + "' failed: " + e.getMessage(), e);
        }
    }
}

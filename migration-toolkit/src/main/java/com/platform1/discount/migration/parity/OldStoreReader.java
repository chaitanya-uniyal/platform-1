package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * The parity checker's reads of PostgreSQL (the old store), each one short and bounded:
 * <ul>
 *   <li>{@link #find}: a batch of keys in one statement ({@code user_id = ANY(?)}, primary-key index lookups);</li>
 *   <li>{@link #sample}: the next n keys after a random point in HASH order ({@code hashtextextended(user_id, 0)},
 *       index {@code entitlements_user_hash_idx}, Flyway V9): an index range scan of n entries. Hash order is
 *       unrelated to when a row was written, so recently written rows (the likeliest to differ) are sampled like any
 *       other: the same method as {@link NewStoreScanner#sample} on ScyllaDB's token ring. The first version used
 *       {@code TABLESAMPLE SYSTEM}, which picks whole pages; updated rows cluster in a few pages, and it saw almost
 *       none of them (HANDBOOK, I2 Phase 5, Wrong assumptions).</li>
 * </ul>
 */
public final class OldStoreReader {

    static final String COLUMNS = "user_id, first_order_eligible, repeat_tier, version, updated_at";
    static final String HASH = "hashtextextended(user_id, 0)";
    static final String FIND = "SELECT " + COLUMNS + " FROM entitlements WHERE user_id = ANY(?)";
    static final String FROM_POINT = "SELECT " + COLUMNS + " FROM entitlements WHERE " + HASH + " >= ? ORDER BY " + HASH + " LIMIT ?";
    static final String BEFORE_POINT = "SELECT " + COLUMNS + " FROM entitlements WHERE " + HASH + " < ? ORDER BY " + HASH + " LIMIT ?";

    private final DataSource dataSource;
    private final int queryTimeoutSeconds;

    public OldStoreReader(DataSource dataSource, int queryTimeoutSeconds) {
        this.dataSource = dataSource;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    /** The rows of these keys that exist, by key; absent keys are simply not in the map. */
    public Map<String, EntitlementRow> find(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(FIND)) {
            s.setQueryTimeout(queryTimeoutSeconds);
            Array array = c.createArrayOf("text", keys.toArray());
            s.setArray(1, array);
            Map<String, EntitlementRow> rows = new HashMap<>(keys.size() * 2);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    EntitlementRow r = SourcePager.map(rs);
                    rows.put(r.userId(), r);
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("looking up " + keys.size() + " keys in PostgreSQL failed: " + e.getMessage(), e);
        }
    }

    /**
     * {@code n} rows in hash order from {@code point} on, continuing from the lowest hash when the end is reached, so a
     * point near the end still gives {@code n} rows. Fewer only if the table has fewer.
     */
    public List<EntitlementRow> sample(long point, int n) {
        try (Connection c = dataSource.getConnection()) {
            List<EntitlementRow> rows = new ArrayList<>(n);
            read(c, FROM_POINT, point, n, rows);
            if (rows.size() < n) {
                read(c, BEFORE_POINT, point, n - rows.size(), rows);
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("sampling PostgreSQL failed: " + e.getMessage(), e);
        }
    }

    private void read(Connection c, String sql, long point, int n, List<EntitlementRow> into) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setQueryTimeout(queryTimeoutSeconds);
            s.setLong(1, point);
            s.setInt(2, n);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    into.add(SourcePager.map(rs));
                }
            }
        }
    }
}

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
 *   <li>{@link #sample}: a random sample with {@code TABLESAMPLE SYSTEM}, which picks whole 8 kB pages at random and
 *       reads only those, so the cost follows the sample size, not the table size. {@code BERNOULLI} (used once by
 *       {@code backfill-verify}) picks single rows but reads every page: a full table scan every round, which a
 *       checker running all day must not do to the live source;</li>
 *   <li>{@link #estimatedRows}: the planner's row estimate ({@code pg_class.reltuples}), to turn a wanted number of
 *       keys into a sampling percentage without counting the table.</li>
 * </ul>
 */
public final class OldStoreReader {

    static final String COLUMNS = "user_id, first_order_eligible, repeat_tier, version, updated_at";
    static final String FIND = "SELECT " + COLUMNS + " FROM entitlements WHERE user_id = ANY(?)";
    static final String SAMPLE = "SELECT " + COLUMNS + " FROM entitlements TABLESAMPLE SYSTEM (?)";
    /** -1 until the table was first analyzed (PostgreSQL 14+). */
    static final String ESTIMATE = "SELECT reltuples::bigint FROM pg_class WHERE oid = 'entitlements'::regclass";
    static final String COUNT = "SELECT count(*) FROM entitlements";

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

    /** About {@code percent}% of the rows, in whole pages chosen at random. */
    public List<EntitlementRow> sample(double percent) {
        if (!(percent > 0) || percent > 100) {
            throw new IllegalArgumentException("percent must be in (0, 100], was " + percent);
        }
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(SAMPLE)) {
            s.setQueryTimeout(queryTimeoutSeconds);
            s.setDouble(1, percent);
            List<EntitlementRow> rows = new ArrayList<>();
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    rows.add(SourcePager.map(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("sampling PostgreSQL failed: " + e.getMessage(), e);
        }
    }

    /** The planner's estimate; counts the table once if it was never analyzed. */
    public long estimatedRows() {
        long estimate = single(ESTIMATE);
        return estimate >= 0 ? estimate : single(COUNT);
    }

    private long single(String sql) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setQueryTimeout(queryTimeoutSeconds);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("estimating the PostgreSQL row count failed: " + e.getMessage(), e);
        }
    }
}

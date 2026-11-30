package com.platform1.discount.migration.parity;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The parity checker's reads of ScyllaDB (the new store) that the service never makes, so they live here and not in
 * {@link ScyllaEntitlementStore}:
 * <ul>
 *   <li>{@link #scan}: every row, through the driver's paging (each page is one request with its own timeout, and
 *       the paging state the server returns says exactly where the next page starts, so no row is skipped or read
 *       twice);</li>
 *   <li>{@link #sample}: the rows whose partition token follows a random token. The token is the Murmur3 hash of
 *       user_id, so neighbouring tokens belong to unrelated users: n consecutive rows from a random start are
 *       a random sample of users, read in one request.</li>
 * </ul>
 */
public final class NewStoreScanner {

    private final CqlSession session;
    private final PreparedStatement all;
    private final PreparedStatement fromToken;
    private final PreparedStatement beforeToken;

    public NewStoreScanner(CqlSession session, String keyspace) {
        this.session = session;
        String select = "SELECT " + OldStoreReader.COLUMNS + " FROM " + keyspace + ".entitlements";
        this.all = session.prepare(select);
        this.fromToken = session.prepare(select + " WHERE token(user_id) >= ? LIMIT ?");
        this.beforeToken = session.prepare(select + " WHERE token(user_id) < ? LIMIT ?");
    }

    /** Hands every row to {@code page}, {@code pageSize} rows at a time, in token order. */
    public void scan(int pageSize, Consumer<List<EntitlementRow>> page) {
        ResultSet rs = session.execute(all.bind().setPageSize(pageSize));
        List<EntitlementRow> batch = new ArrayList<>(pageSize);
        for (Row row : rs) {
            batch.add(ScyllaEntitlementStore.map(row));
            if (batch.size() == pageSize) {
                page.accept(batch);
                batch = new ArrayList<>(pageSize);
            }
        }
        if (!batch.isEmpty()) {
            page.accept(batch);
        }
    }

    /**
     * {@code n} rows from {@code token} on, continuing from the start of the ring when the end is reached (the token
     * range is a ring), so a start near the end still gives {@code n} rows. Fewer only if the table has fewer.
     */
    public List<EntitlementRow> sample(long token, int n) {
        List<EntitlementRow> rows = new ArrayList<>(n);
        for (Row row : session.execute(fromToken.bind(token, n))) {
            rows.add(ScyllaEntitlementStore.map(row));
        }
        if (rows.size() < n) {
            for (Row row : session.execute(beforeToken.bind(token, n - rows.size()))) {
                rows.add(ScyllaEntitlementStore.map(row));
            }
        }
        return rows;
    }
}

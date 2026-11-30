package com.platform1.discount.migration.scylla;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import java.time.Instant;
import java.util.Optional;

/**
 * Entitlements in ScyllaDB: the two queries of the workload, nothing else.
 *
 * <p><b>"Only if newer" without a read.</b> Every write sets its cell timestamp to the entitlement version
 * ({@code USING TIMESTAMP version}). The store keeps, per cell, the value with the highest timestamp, so the highest
 * version wins whatever order the writes arrive in, and replaying a write is harmless. PostgreSQL does the same with
 * {@code ON CONFLICT ... WHERE version < new}; here it costs one round trip instead of a lightweight transaction.
 *
 * <p>Two rules make that true, and every writer of the table must follow them (tests show what breaks otherwise):
 * <ol>
 *   <li>Always {@code USING TIMESTAMP version}. A write without it is stamped with the server clock in microseconds
 *       (about 1.7e15), which beats every real version forever.</li>
 *   <li>One version = one content. Last-write-wins is per cell, not per row: two different rows written with the same
 *       version are merged cell by cell into a row nobody wrote.</li>
 * </ol>
 * Unlike PostgreSQL, {@link #upsert} cannot tell whether the write won: finding out would need a read.
 */
public final class ScyllaEntitlementStore {

    private final CqlSession session;
    private final PreparedStatement select;
    private final PreparedStatement insert;

    public ScyllaEntitlementStore(CqlSession session, String keyspace) {
        this.session = session;
        this.select = session.prepare("SELECT user_id, first_order_eligible, repeat_tier, version, updated_at FROM "
                + keyspace + ".entitlements WHERE user_id = ?");
        this.insert = session.prepare("INSERT INTO " + keyspace + ".entitlements "
                + "(user_id, first_order_eligible, repeat_tier, version, updated_at) VALUES (?, ?, ?, ?, ?) USING TIMESTAMP ?");
    }

    public Optional<EntitlementRow> find(String userId) {
        Row row = session.execute(select.bind(userId)).one();
        return row == null ? Optional.empty() : Optional.of(map(row));
    }

    /** Writes the row with cell timestamp = version: applied if newer than what is stored, otherwise a no-op. */
    public void upsert(EntitlementRow e) {
        session.execute(insert.bind(e.userId(), e.firstOrderEligible(), e.repeatTier(), e.version(), e.updatedAt(), e.version()));
    }

    static EntitlementRow map(Row row) {
        Instant updatedAt = row.getInstant("updated_at");
        return new EntitlementRow(row.getString("user_id"), row.getBoolean("first_order_eligible"),
                row.getString("repeat_tier"), row.getLong("version"), updatedAt);
    }
}

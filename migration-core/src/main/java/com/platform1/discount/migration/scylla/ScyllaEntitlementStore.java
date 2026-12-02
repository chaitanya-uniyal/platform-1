package com.platform1.discount.migration.scylla;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.EntitlementWriter;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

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
public final class ScyllaEntitlementStore implements EntitlementWriter {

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

    /** A read with the session's request timeout (the write path's: it waits for the store anyway). */
    public Optional<EntitlementRow> find(String userId) {
        return read(select.bind(userId));
    }

    /**
     * A read bounded by {@code timeout} instead of the session's request timeout: for reads on a request path with a
     * fallback, where a slow answer costs more than none (discount-service's read cutover).
     */
    public Optional<EntitlementRow> find(String userId, Duration timeout) {
        return read(select.bind(userId).setTimeout(timeout));
    }

    private Optional<EntitlementRow> read(BoundStatement statement) {
        Row row = session.execute(statement).one();
        return row == null ? Optional.empty() : Optional.of(map(row));
    }

    /** The same read, asynchronous: page-sized comparisons send all lookups at once. */
    public CompletionStage<Optional<EntitlementRow>> findAsync(String userId) {
        return session.executeAsync(select.bind(userId)).thenApply(rs -> {
            Row row = rs.one();
            return row == null ? Optional.<EntitlementRow>empty() : Optional.of(map(row));
        });
    }

    /** Writes the row with cell timestamp = version: applied if newer than what is stored, otherwise a no-op. */
    public void upsert(EntitlementRow e) {
        session.execute(bind(e));
    }

    /** The same write, asynchronous: the backfill sends a page's rows together and waits for all of them. */
    @Override
    public CompletionStage<Void> upsertAsync(EntitlementRow e) {
        return session.executeAsync(bind(e)).thenApply(rs -> null);
    }

    private BoundStatement bind(EntitlementRow e) {
        return insert.bind(e.userId(), e.firstOrderEligible(), e.repeatTier(), e.version(), toCqlPrecision(e.updatedAt()),
                e.version());
    }

    /**
     * CQL {@code timestamp} keeps milliseconds; PostgreSQL {@code timestamptz} keeps microseconds. The conversion is
     * TRUNCATION, done here explicitly (not left to the driver), and every writer must use this same function: two
     * paths that converted differently would write one version with two contents, which merge cell by cell (rule 2).
     * Comparisons between the stores (parity) compare updated_at at this precision. updated_at is informational:
     * ordering comes from version.
     */
    public static Instant toCqlPrecision(Instant t) {
        return t.truncatedTo(ChronoUnit.MILLIS);
    }

    /** One result row of the entitlement columns (in the order of the SELECT above), for every reader of the table. */
    public static EntitlementRow map(Row row) {
        Instant updatedAt = row.getInstant("updated_at");
        return new EntitlementRow(row.getString("user_id"), row.getBoolean("first_order_eligible"),
                row.getString("repeat_tier"), row.getLong("version"), updatedAt);
    }
}

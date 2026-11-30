package com.platform1.discount.dualwrite;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The transactional outbox ({@code entitlement_outbox}, V8): ScyllaDB writes owed by DUAL_OLD_PRIMARY, recorded in the
 * same PostgreSQL transaction as the entitlement write.
 */
@Repository
public class EntitlementOutbox {

    /** A claimed row: the write to make and how many attempts it has had (including this one). */
    public record Pending(long id, EntitlementRow row, int attempts) {
    }

    public record Backlog(long rows, double oldestAgeSeconds) {
    }

    private final JdbcClient jdbc;

    public EntitlementOutbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run inside the transaction that writes the PostgreSQL entitlement. */
    public long enqueue(EntitlementRow r) {
        return jdbc.sql("INSERT INTO entitlement_outbox (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                        + "VALUES (:u, :e, :t, :v, :at) RETURNING outbox_id")
                .param("u", r.userId()).param("e", r.firstOrderEligible()).param("t", r.repeatTier())
                .param("v", r.version()).param("at", OffsetDateTime.ofInstant(r.updatedAt(), ZoneOffset.UTC))
                .query(Long.class).single();
    }

    public void delete(long id) {
        jdbc.sql("DELETE FROM entitlement_outbox WHERE outbox_id = :id").param("id", id).update();
    }

    /**
     * Claims up to {@code limit} due rows older than {@code minAge} by pushing their next attempt {@code lease} into
     * the future, in one statement. SKIP LOCKED: two relays (two service instances) never claim the same row at once;
     * if a relay dies, its rows become due again when the lease runs out. Delivery is at-least-once and the write is
     * idempotent, so a row delivered twice is harmless.
     */
    public List<Pending> claimDue(int limit, Duration minAge, Duration lease) {
        return jdbc.sql("""
                        UPDATE entitlement_outbox SET next_attempt_at = now() + make_interval(secs => :lease),
                                                      attempts = attempts + 1
                         WHERE outbox_id IN (SELECT outbox_id FROM entitlement_outbox
                                              WHERE next_attempt_at <= now()
                                                AND created_at <= now() - make_interval(secs => :minAge)
                                              ORDER BY next_attempt_at LIMIT :limit
                                              FOR UPDATE SKIP LOCKED)
                        RETURNING outbox_id, user_id, first_order_eligible, repeat_tier, version, updated_at, attempts
                        """)
                .param("lease", lease.toMillis() / 1000.0).param("minAge", minAge.toMillis() / 1000.0).param("limit", limit)
                .query((rs, n) -> new Pending(rs.getLong("outbox_id"),
                        new EntitlementRow(rs.getString("user_id"), rs.getBoolean("first_order_eligible"),
                                rs.getString("repeat_tier"), rs.getLong("version"),
                                rs.getObject("updated_at", OffsetDateTime.class).toInstant()),
                        rs.getInt("attempts")))
                .list();
    }

    public void retryLater(long id, Duration delay, String error) {
        jdbc.sql("UPDATE entitlement_outbox SET next_attempt_at = now() + make_interval(secs => :d), last_error = :err "
                        + "WHERE outbox_id = :id")
                .param("d", delay.toMillis() / 1000.0).param("err", error == null ? null : error.substring(0, Math.min(500, error.length())))
                .param("id", id).update();
    }

    public Backlog backlog() {
        return jdbc.sql("SELECT count(*) AS n, coalesce(extract(epoch FROM now() - min(created_at)), 0) AS age "
                        + "FROM entitlement_outbox")
                .query((rs, n) -> new Backlog(rs.getLong("n"), rs.getDouble("age"))).single();
    }
}

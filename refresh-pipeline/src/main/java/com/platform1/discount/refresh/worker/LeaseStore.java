package com.platform1.discount.refresh.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Leases on refresh.shards. Every statement decides with the database's clock ({@code clock_timestamp()}), so the
 * workers' own clocks never matter.
 *
 * <ul>
 *   <li><b>claim</b>: ONE statement picks an unfinished shard whose lease is empty or expired and takes it: owner,
 *       expiry, epoch + 1. {@code FOR UPDATE SKIP LOCKED} lets concurrent claimers pass each other instead of queueing,
 *       and the row lock means two claimers can never both take one shard. The most expensive shard goes first, so
 *       the pool schedules like LPT (longest first).</li>
 *   <li><b>renew</b> (inside every write-batch transaction, before the upserts): extends the lease only if this
 *       worker still owns it at this epoch and it has not expired. Otherwise the batch rolls back: a worker that was
 *       too slow cannot commit after a takeover. The lease is renewed by PROGRESS, not by a heartbeat thread, so a
 *       stuck worker loses its shard instead of keeping it alive forever.</li>
 *   <li><b>complete</b>: the same condition, then the shard is done and holds no lease.</li>
 * </ul>
 */
public final class LeaseStore {

    static final String CLAIM_SQL = """
            WITH next AS (
                SELECT cycle_id, shard_no FROM refresh.shards
                WHERE cycle_id = ? AND completed_at IS NULL
                  AND (lease_expires_at IS NULL OR lease_expires_at <= clock_timestamp())
                ORDER BY est_cost_us DESC, shard_no
                LIMIT 1
                FOR UPDATE SKIP LOCKED)
            UPDATE refresh.shards s
            SET lease_owner = ?, lease_epoch = s.lease_epoch + 1, attempts = s.attempts + 1,
                lease_expires_at = clock_timestamp() + make_interval(secs => ?)
            FROM next
            WHERE s.cycle_id = next.cycle_id AND s.shard_no = next.shard_no
            RETURNING s.shard_no, s.start_key, s.end_key, s.lease_epoch""";
    private static final String HELD = " WHERE cycle_id = ? AND shard_no = ? AND lease_owner = ? AND lease_epoch = ?"
            + " AND lease_expires_at > clock_timestamp() AND completed_at IS NULL";
    static final String RENEW_SQL = "UPDATE refresh.shards SET lease_expires_at = clock_timestamp() + "
            + "make_interval(secs => ?)" + HELD;
    static final String COMPLETE_SQL = "UPDATE refresh.shards SET completed_at = clock_timestamp(), completed_by = ?, "
            + "lease_expires_at = NULL, measured_ms = ?, measured_users = ?, measured_orders = ?" + HELD;

    /** Shards of a cycle by state, at one moment. */
    public record Progress(long total, long completed, long leased) {

        public boolean done() {
            return completed == total;
        }
    }

    private final DataSource dataSource;
    private final double ttlSeconds;

    public LeaseStore(DataSource dataSource, Duration ttl) {
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("lease ttl must be positive, was " + ttl);
        }
        this.dataSource = dataSource;
        this.ttlSeconds = ttl.toNanos() / 1e9;
    }

    /** @return the shard now leased to {@code owner}, or empty if no shard is claimable right now */
    public Optional<ShardLease> claim(long cycleId, String owner) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(CLAIM_SQL)) {
            s.setLong(1, cycleId);
            s.setString(2, owner);
            s.setDouble(3, ttlSeconds);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next()
                        ? Optional.of(new ShardLease(cycleId, rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4), owner))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("claiming a shard of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Extends the lease inside the CALLER's transaction (the write batch), which also row-locks the shard until that
     * transaction ends: a takeover waits for the batch, and the next batch of the old owner then finds the lease gone.
     *
     * @throws LeaseLostException if the lease expired or moved to another epoch
     */
    public void renew(Connection batchTransaction, ShardLease lease) throws SQLException {
        try (PreparedStatement s = batchTransaction.prepareStatement(RENEW_SQL)) {
            s.setDouble(1, ttlSeconds);
            bindHeld(s, 2, lease);
            if (s.executeUpdate() != 1) {
                throw new LeaseLostException(lease);
            }
        }
    }

    /** @return false if the lease was lost before completion (another worker owns, or will redo, the shard) */
    public boolean complete(ShardLease lease, long millis, long users, long orders) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(COMPLETE_SQL)) {
            s.setString(1, lease.owner());
            s.setLong(2, millis);
            s.setLong(3, users);
            s.setLong(4, orders);
            bindHeld(s, 5, lease);
            return s.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("completing " + lease + " failed: " + e.getMessage(), e);
        }
    }

    /** Gives a held lease back at once (the worker failed and stops), so another worker need not wait for the expiry. */
    public void release(ShardLease lease) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "UPDATE refresh.shards SET lease_expires_at = clock_timestamp()" + HELD)) {
            bindHeld(s, 1, lease);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("releasing " + lease + " failed: " + e.getMessage(), e);
        }
    }

    public Progress progress(long cycleId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT count(*), count(completed_at), count(*) FILTER (WHERE lease_expires_at > clock_timestamp()) "
                        + "FROM refresh.shards WHERE cycle_id = ?")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return new Progress(rs.getLong(1), rs.getLong(2), rs.getLong(3));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading the progress of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    /** PLANNED -> RUNNING (only the first caller changes it). @return false if the cycle is missing or already DONE */
    public boolean start(long cycleId) {
        execute(cycleId, "UPDATE refresh.cycles SET status = 'RUNNING', started_at = clock_timestamp() "
                + "WHERE cycle_id = ? AND status = 'PLANNED'");
        return status(cycleId).filter("RUNNING"::equals).isPresent();
    }

    /** RUNNING -> DONE once every shard is completed. @return true if the cycle is DONE (by this call or before) */
    public boolean finish(long cycleId) {
        execute(cycleId, "UPDATE refresh.cycles SET status = 'DONE', finished_at = clock_timestamp() "
                + "WHERE cycle_id = ? AND status = 'RUNNING' AND NOT EXISTS (SELECT 1 FROM refresh.shards "
                + "WHERE shards.cycle_id = cycles.cycle_id AND completed_at IS NULL)");
        return status(cycleId).filter("DONE"::equals).isPresent();
    }

    public Optional<String> status(long cycleId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement s = c.prepareStatement("SELECT status FROM refresh.cycles WHERE cycle_id = ?")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    private void execute(long cycleId, String sql) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setLong(1, cycleId);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("updating cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    private static void bindHeld(PreparedStatement s, int first, ShardLease lease) throws SQLException {
        s.setLong(first, lease.cycleId());
        s.setInt(first + 1, lease.shardNo());
        s.setString(first + 2, lease.owner());
        s.setLong(first + 3, lease.epoch());
    }
}

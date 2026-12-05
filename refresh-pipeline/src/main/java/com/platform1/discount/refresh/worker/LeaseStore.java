package com.platform1.discount.refresh.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Leases and checkpoints on refresh.shards (the checkpoint table). Every statement decides with the database's clock
 * ({@code clock_timestamp()}), so the workers' own clocks never matter.
 *
 * <pre>
 *   PENDING --claim--> RUNNING --complete--> DONE
 *                         |  \--fail (failures < max)--> PENDING      (another attempt, from the checkpoint)
 *                         |   \-fail (failures = max)--> FAILED       (out of the cycle until retry-failed)
 *                         \--lease expires (owner dead or stuck)--> claimable again, still RUNNING, from the checkpoint
 * </pre>
 * <ul>
 *   <li><b>claim</b>: ONE statement picks a PENDING shard, or a RUNNING one whose lease expired, and takes it: owner,
 *       expiry, epoch + 1, state RUNNING. {@code FOR UPDATE SKIP LOCKED} lets concurrent claimers pass each other, and
 *       the row lock means two claimers can never take one shard. The most expensive shard goes first (LPT). The
 *       claim returns the checkpoint ({@code last_key}): the new owner continues after it.</li>
 *   <li><b>renew</b> (first statement of every write batch): extends the lease and records the checkpoint (the
 *       batch's last user) and the heartbeat, only if this worker still holds the lease at this epoch. It commits with
 *       the batch's writes or not at all, so the checkpoint is exactly the committed work.</li>
 *   <li><b>complete</b> / <b>fail</b> / <b>release</b>: the same "still held" condition.</li>
 * </ul>
 */
public final class LeaseStore {

    static final String CLAIM_SQL = """
            WITH next AS (
                SELECT cycle_id, shard_no FROM refresh.shards
                WHERE cycle_id = ? AND state IN ('PENDING', 'RUNNING')
                  AND (lease_expires_at IS NULL OR lease_expires_at <= clock_timestamp())
                ORDER BY est_cost_us DESC, shard_no
                LIMIT 1
                FOR UPDATE SKIP LOCKED)
            UPDATE refresh.shards s
            SET state = 'RUNNING', lease_owner = ?, lease_epoch = s.lease_epoch + 1, attempts = s.attempts + 1,
                lease_expires_at = clock_timestamp() + make_interval(secs => ?)
            FROM next
            WHERE s.cycle_id = next.cycle_id AND s.shard_no = next.shard_no
            RETURNING s.shard_no, s.start_key, s.end_key, s.last_key, s.lease_epoch""";
    private static final String HELD = " WHERE cycle_id = ? AND shard_no = ? AND lease_owner = ? AND lease_epoch = ?"
            + " AND lease_expires_at > clock_timestamp() AND state = 'RUNNING'";
    static final String RENEW_SQL = "UPDATE refresh.shards SET lease_expires_at = clock_timestamp() + "
            + "make_interval(secs => ?), heartbeat_at = clock_timestamp(), last_key = coalesce(?, last_key), "
            + "changed_rows = coalesce(changed_rows, 0) + ?" + HELD;
    static final String COMPLETE_SQL = "UPDATE refresh.shards SET state = 'DONE', completed_at = clock_timestamp(), "
            + "completed_by = ?, heartbeat_at = clock_timestamp(), lease_expires_at = NULL, measured_ms = ?, "
            + "measured_users = ?, measured_orders = ?" + HELD;
    static final String FAIL_SQL = """
            UPDATE refresh.shards SET
                failures = failures + 1,
                last_error = ?,
                state = CASE WHEN failures + 1 >= ? THEN 'FAILED' ELSE 'PENDING' END,
                failed_at = CASE WHEN failures + 1 >= ? THEN clock_timestamp() END,
                lease_expires_at = CASE WHEN failures + 1 >= ? THEN NULL ELSE clock_timestamp() END""" + HELD
            + " RETURNING state";

    /**
     * Shards of a cycle at one moment.
     *
     * @param leased    held by a live lease (being worked on)
     * @param claimable PENDING, or RUNNING with an expired lease (its owner died or stalled)
     */
    public record Progress(long total, long completed, long leased, long failed, long claimable) {

        public boolean done() {
            return completed == total;
        }
    }

    /** A shard taken out of the cycle after too many failures. */
    public record FailedShard(int shardNo, int failures, String lastError) {
    }

    private static final String UNIQUE_VIOLATION = "23505";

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
                        ? Optional.of(new ShardLease(cycleId, rs.getInt(1), rs.getString(2), rs.getString(3),
                                rs.getString(4), rs.getLong(5), owner))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("claiming a shard of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Extends the lease and writes the checkpoint inside the CALLER's transaction (the write batch), which also
     * row-locks the shard until that transaction ends: a takeover waits for the batch, and the next batch of the old
     * owner then finds the lease gone.
     *
     * @param lastKey the batch's last user (null keeps the previous checkpoint)
     * @throws LeaseLostException if the lease expired or moved to another epoch
     */
    public void renew(Connection batchTransaction, ShardLease lease, String lastKey) throws SQLException {
        renew(batchTransaction, lease, lastKey, 0);
    }

    /**
     * @param changedRows the batch's changed (dry run: would-change) rows, added to the shard's count in the batch's
     *                    own transaction (I3a Phase 8): like the checkpoint, the count is exactly the committed work,
     *                    whoever completes the shard and however often it is taken over
     */
    public void renew(Connection batchTransaction, ShardLease lease, String lastKey, long changedRows)
            throws SQLException {
        try (PreparedStatement s = batchTransaction.prepareStatement(RENEW_SQL)) {
            s.setDouble(1, ttlSeconds);
            s.setString(2, lastKey);
            s.setLong(3, changedRows);
            bindHeld(s, 4, lease);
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

    /**
     * Records a failed attempt: back to PENDING (claimable at once, from its checkpoint), or FAILED once it has failed
     * {@code maxFailures} times, so a shard that always fails (a poison shard) cannot consume workers forever.
     *
     * @return the new state, or empty if the lease was no longer held
     */
    public Optional<String> fail(ShardLease lease, String error, int maxFailures) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(FAIL_SQL)) {
            s.setString(1, error == null ? "" : error.length() > 2_000 ? error.substring(0, 2_000) : error);
            s.setInt(2, maxFailures);
            s.setInt(3, maxFailures);
            s.setInt(4, maxFailures);
            bindHeld(s, 5, lease);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("recording the failure of " + lease + " failed: " + e.getMessage(), e);
        }
    }

    /** Gives a held lease back at once, not as a failure (the write strategy refused): PENDING, claimable now. */
    public void release(ShardLease lease) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "UPDATE refresh.shards SET state = 'PENDING', lease_expires_at = clock_timestamp()" + HELD)) {
            bindHeld(s, 1, lease);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("releasing " + lease + " failed: " + e.getMessage(), e);
        }
    }

    public Progress progress(long cycleId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement("""
                SELECT count(*), count(*) FILTER (WHERE state = 'DONE'),
                       count(*) FILTER (WHERE state = 'RUNNING' AND lease_expires_at > clock_timestamp()),
                       count(*) FILTER (WHERE state = 'FAILED'),
                       count(*) FILTER (WHERE state = 'PENDING'
                                           OR (state = 'RUNNING' AND lease_expires_at <= clock_timestamp()))
                FROM refresh.shards WHERE cycle_id = ?""")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return new Progress(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading the progress of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    public List<FailedShard> failedShards(long cycleId) {
        List<FailedShard> failed = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT shard_no, failures, last_error FROM refresh.shards WHERE cycle_id = ? AND state = 'FAILED' "
                        + "ORDER BY shard_no")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    failed.add(new FailedShard(rs.getInt(1), rs.getInt(2), rs.getString(3)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading failed shards of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
        return List.copyOf(failed);
    }

    /** FAILED -> PENDING with the failure count cleared (after the cause is fixed); the checkpoint is kept. */
    public int retryFailed(long cycleId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "UPDATE refresh.shards SET state = 'PENDING', failures = 0, failed_at = NULL "
                        + "WHERE cycle_id = ? AND state = 'FAILED'")) {
            s.setLong(1, cycleId);
            return s.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("retrying failed shards of cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * PLANNED -> RUNNING (only the first caller changes it; later processes join the running cycle).
     *
     * @return false if the cycle is missing or already DONE
     * @throws AnotherCycleRunningException if a different cycle is RUNNING (refresh V5: one at a time)
     */
    public boolean start(long cycleId) {
        try {
            execute(cycleId, "UPDATE refresh.cycles SET status = 'RUNNING', started_at = clock_timestamp() "
                    + "WHERE cycle_id = ? AND status = 'PLANNED'");
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof SQLException sql && UNIQUE_VIOLATION.equals(sql.getSQLState())) {
                throw new AnotherCycleRunningException(cycleId);
            }
            throw e;
        }
        return status(cycleId).filter("RUNNING"::equals).isPresent();
    }

    /** RUNNING -> DONE once every shard is DONE. @return true if the cycle is DONE (by this call or before) */
    public boolean finish(long cycleId) {
        execute(cycleId, "UPDATE refresh.cycles SET status = 'DONE', finished_at = clock_timestamp() "
                + "WHERE cycle_id = ? AND status = 'RUNNING' AND NOT EXISTS (SELECT 1 FROM refresh.shards "
                + "WHERE shards.cycle_id = cycles.cycle_id AND state <> 'DONE')");
        return status(cycleId).filter("DONE"::equals).isPresent();
    }

    /** A DRY_RUN cycle writes no entitlement (refresh V6); empty if the cycle does not exist. */
    public Optional<Boolean> dryRun(long cycleId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement s = c.prepareStatement("SELECT mode = 'DRY_RUN' FROM refresh.cycles WHERE cycle_id = ?")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? Optional.of(rs.getBoolean(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
    }

    /** The rows the cycle's committed batches changed (or would change), counted with their checkpoints. */
    public long changedRows(long cycleId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT coalesce(sum(changed_rows), 0) FROM refresh.shards WHERE cycle_id = ?")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading cycle " + cycleId + " failed: " + e.getMessage(), e);
        }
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

package com.platform1.discount.refresh.process;

import com.platform1.discount.refresh.compute.EntitlementRecompute;
import com.platform1.discount.refresh.compute.RecomputedEntitlement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * Recomputes and writes the entitlements of the users in ONE key range, {@code startKey <= user_id < endKey}
 * (null = unbounded), for one refresh cycle: the pipeline's unit of work (a shard). One streaming read of the range's
 * orders in key order, one fold per user ({@link EntitlementRecompute}), upserts in batches.
 *
 * <p><b>Idempotent writes, stamped with the cycle</b> (Phase 5). A row is written only if the refresh CHANGES it:
 * <ul>
 *   <li>the history is newer than the row (a missed order event), or</li>
 *   <li>same version, different content (new rules), and the row was not already changed by a LATER cycle.</li>
 * </ul>
 * A written row gets {@code refresh_cycle_id = cycleId}. So replaying a shard (a takeover, a resume, a rerun) writes
 * nothing that is already right and never duplicates anything; an equal row is not rewritten (no WAL, no dead tuple,
 * {@code updated_at} keeps meaning "last changed"); a row a newer cycle changed is never set back by an older one; a
 * row an order event made newer than the history is kept. Unchanged rows are left out before the upsert
 * ({@link WriteRule}): an upsert that skips still locks the row, which rewrites its header.
 *
 * <p>Every batch transaction first runs the caller's {@link BatchGuard} (a worker's lease and checkpoint), then
 * re-reads the write strategy {@code FOR SHARE} and stops unless it is OLD_ONLY. The old job keeps its own, earlier
 * write rule (it is the frozen baseline).
 *
 * <p><b>Paced writes</b> (Phase 6). Before a batch's write transaction opens, the rows it will write are taken from
 * the {@link WriteThrottle} (which may wait); the time the store then takes for the upserts and the commit goes back to
 * it as the latency signal. The wait holds no transaction: no lease row, no strategy row, no entitlement is locked
 * while a worker waits.
 */
public final class RangeProcessor implements RangeWork {

    static final String UPSERT_SQL = """
            INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at, refresh_cycle_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE SET
                first_order_eligible = EXCLUDED.first_order_eligible,
                repeat_tier = EXCLUDED.repeat_tier,
                version = EXCLUDED.version,
                updated_at = EXCLUDED.updated_at,
                refresh_cycle_id = EXCLUDED.refresh_cycle_id
            WHERE entitlements.version < EXCLUDED.version
               OR (entitlements.version = EXCLUDED.version
                   AND (entitlements.first_order_eligible, entitlements.repeat_tier)
                       IS DISTINCT FROM (EXCLUDED.first_order_eligible, EXCLUDED.repeat_tier)
                   AND coalesce(entitlements.refresh_cycle_id, 0) <= EXCLUDED.refresh_cycle_id)""";
    static final String CURRENT_SQL = "SELECT user_id, first_order_eligible, repeat_tier, version, refresh_cycle_id "
            + "FROM entitlements WHERE user_id = ANY (?)";
    static final String SAMPLE_SQL = "INSERT INTO refresh.dry_run_samples (cycle_id, user_id, stored_eligible, "
            + "stored_tier, stored_version, computed_eligible, computed_tier, computed_version) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";   // a replay after a takeover
    private static final String STRATEGY_SQL =
            "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy' FOR SHARE";

    /** The stamp of writes that belong to no cycle (calibration). */
    public static final long NO_CYCLE = 0;

    private final DataSource dataSource;
    private final ProcessProperties properties;
    private final Clock clock;
    private final long cycleId;
    private final WriteThrottle throttle;
    private final boolean dryRun;

    /** Unpaced ({@link WriteThrottle#NONE}): calibration and measure-plan measure the store's full-speed cost. */
    public RangeProcessor(DataSource dataSource, ProcessProperties properties, Clock clock, long cycleId) {
        this(dataSource, properties, clock, cycleId, WriteThrottle.NONE);
    }

    /**
     * @param cycleId  the stamp of every row this processor changes ({@link #NO_CYCLE} for calibration)
     * @param throttle paces the rows written; shared by every worker of the process
     */
    public RangeProcessor(DataSource dataSource, ProcessProperties properties, Clock clock, long cycleId,
                          WriteThrottle throttle) {
        this(dataSource, properties, clock, cycleId, throttle, false);
    }

    /**
     * @param dryRun compute and compare every user, write none (I3a Phase 8): a batch still runs the guard (lease and
     *               checkpoint, so a dry run resumes and is fenced like a real one) but takes no throttle permit, does
     *               not check the write strategy (it writes nothing) and sends no upsert; {@link RangeResult#written()}
     *               counts the rows that WOULD change, and the first such user of each batch is kept in
     *               refresh.dry_run_samples (V7)
     */
    public RangeProcessor(DataSource dataSource, ProcessProperties properties, Clock clock, long cycleId,
                          WriteThrottle throttle, boolean dryRun) {
        if (cycleId < 0) {
            throw new IllegalArgumentException("cycleId must be >= 0, was " + cycleId);
        }
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
        this.cycleId = cycleId;
        this.throttle = throttle;
        this.dryRun = dryRun;
    }

    /**
     * @param resumeAfter the checkpoint: users up to and including it are already written (null = from startKey)
     * @param guard       runs first in every write-batch transaction (the worker's lease and checkpoint), before the
     *                    strategy check
     * @throws RefreshRefusedException if the write strategy is (or becomes) anything but OLD_ONLY
     */
    @Override
    public RangeResult process(String startKey, String resumeAfter, String endKey, BatchGuard guard) {
        long start = System.nanoTime();
        try (Connection read = dataSource.getConnection(); Connection write = dataSource.getConnection()) {
            write.setAutoCommit(false);
            read.setAutoCommit(false);   // a cursor (fetchSize) streams only inside a transaction
            read.setReadOnly(true);
            Batch batch = new Batch(write, guard);
            long users = 0;
            long orders = 0;
            String lower = resumeAfter != null ? resumeAfter : startKey;
            try (PreparedStatement q = read.prepareStatement(readSql(startKey, resumeAfter, endKey))) {
                int i = 1;
                if (lower != null) {
                    q.setString(i++, lower);
                }
                if (endKey != null) {
                    q.setString(i, endKey);
                }
                q.setFetchSize(properties.fetchSize());
                try (ResultSet rs = q.executeQuery()) {
                    EntitlementRecompute current = null;
                    while (rs.next()) {
                        String userId = rs.getString(1);
                        if (current == null || !current.userId().equals(userId)) {
                            if (current != null) {
                                batch.add(current.result());
                                users++;
                            }
                            current = new EntitlementRecompute(userId);
                        }
                        current.add(rs.getString(2), rs.getLong(3));
                        orders++;
                    }
                    if (current != null) {
                        batch.add(current.result());
                        users++;
                    }
                }
            }
            batch.flush();
            read.commit();
            return new RangeResult(users, orders, batch.written, batch.skipped, batch.nanos, System.nanoTime() - start,
                    batch.throttleNanos);
        } catch (SQLException e) {
            throw new IllegalStateException("range [" + startKey + ", " + endKey + ") failed: " + e.getMessage(), e);
        }
    }

    /**
     * Fixed statements, one per shape of bounds (no "? IS NULL OR" predicates, which can hide the index from a generic
     * plan). A resume reads strictly after the checkpoint ({@code >}); a fresh range from its start ({@code >=}).
     */
    static String readSql(String startKey, String resumeAfter, String endKey) {
        String lower = resumeAfter != null ? "user_id > ?" : startKey != null ? "user_id >= ?" : null;
        String upper = endKey != null ? "user_id < ?" : null;
        String where = lower == null && upper == null ? ""
                : " WHERE " + (lower == null ? upper : upper == null ? lower : lower + " AND " + upper);
        return "SELECT user_id, status, state_version FROM refresh.order_history" + where + " ORDER BY user_id, order_seq";
    }

    private final class Batch {

        private final Connection c;
        private final BatchGuard guard;
        private final PreparedStatement upsert;
        private final PreparedStatement current;
        private final List<RecomputedEntitlement> pending = new ArrayList<>();
        long written;
        long skipped;
        long nanos;
        long throttleNanos;

        Batch(Connection c, BatchGuard guard) throws SQLException {
            this.c = c;
            this.guard = guard;
            this.upsert = c.prepareStatement(UPSERT_SQL);
            this.current = c.prepareStatement(CURRENT_SQL);
        }

        void add(RecomputedEntitlement e) throws SQLException {
            pending.add(e);
            if (pending.size() >= properties.batchSize()) {
                flush();
            }
        }

        /**
         * The current rows of the batch's users (a plain read, no lock; its transaction ends before any wait), the rows
         * that change ({@link WriteRule}), the throttle's permission for them (may wait, holding nothing), then ONE
         * transaction: the guard (lease, checkpoint) with the batch's last user, the strategy check, the upserts and
         * the commit. A batch that changes nothing still runs the guard: the checkpoint moves and the lease is renewed.
         */
        void flush() throws SQLException {
            if (pending.isEmpty()) {
                return;
            }
            long t = System.nanoTime();
            Map<String, WriteRule.Stored> stored = currentRows();
            c.commit();   // ends the read's transaction: nothing stays open while the throttle waits
            List<RecomputedEntitlement> changing = new ArrayList<>();
            for (RecomputedEntitlement e : pending) {
                if (WriteRule.changes(stored.get(e.userId()), e, cycleId)) {
                    changing.add(e);
                }
            }
            if (!changing.isEmpty() && !dryRun) {
                throttleNanos += throttle.acquire(changing.size());
            }
            try {
                guard.check(c, pending.get(pending.size() - 1).userId(), changing.size());
            } catch (SQLException | RuntimeException e) {
                rollbackKeeping(e);
                throw e;
            }
            if (dryRun) {
                if (!changing.isEmpty()) {
                    sample(changing.get(0), stored.get(changing.get(0).userId()));
                }
                c.commit();   // the guard's lease renewal, checkpoint and sample; no entitlement is touched
                written += changing.size();
                skipped += pending.size() - changing.size();
                pending.clear();
                nanos += System.nanoTime() - t;
                return;
            }
            try (PreparedStatement s = c.prepareStatement(STRATEGY_SQL); ResultSet rs = s.executeQuery()) {
                String strategy = rs.next() ? rs.getString(1) : null;
                if (!"OLD_ONLY".equals(strategy)) {
                    c.rollback();
                    throw new RefreshRefusedException("entitlement-write-strategy is " + strategy + ", not OLD_ONLY: the "
                            + "refresh writes PostgreSQL only and would leave ScyllaDB behind; " + written
                            + " rows of this range were written before this batch");
                }
            }
            Timestamp now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
            for (RecomputedEntitlement e : changing) {
                upsert.setString(1, e.userId());
                upsert.setBoolean(2, e.firstOrderEligible());
                upsert.setString(3, e.repeatTier());
                upsert.setLong(4, e.version());
                upsert.setTimestamp(5, now);
                upsert.setLong(6, cycleId);
                upsert.addBatch();
            }
            long changed = 0;
            long w = System.nanoTime();
            if (!changing.isEmpty()) {
                for (int n : upsert.executeBatch()) {
                    changed += n;   // 0 if a concurrent change made the SQL WHERE refuse it
                }
            }
            c.commit();
            if (!changing.isEmpty()) {
                throttle.record(changing.size(), System.nanoTime() - w);
            }
            written += changed;
            skipped += pending.size() - changed;
            pending.clear();
            nanos += System.nanoTime() - t;
        }

        /** One row of refresh.dry_run_samples (V7): what the user has and what the cycle would write. */
        private void sample(RecomputedEntitlement computed, WriteRule.Stored was) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(SAMPLE_SQL)) {
                s.setLong(1, cycleId);
                s.setString(2, computed.userId());
                s.setObject(3, was == null ? null : was.firstOrderEligible(), Types.BOOLEAN);
                s.setString(4, was == null ? null : was.repeatTier());
                s.setObject(5, was == null ? null : was.version(), Types.BIGINT);
                s.setBoolean(6, computed.firstOrderEligible());
                s.setString(7, computed.repeatTier());
                s.setLong(8, computed.version());
                s.executeUpdate();
            }
        }

        /**
         * Rolls back, keeping {@code e} as THE error (sweep after I3a): after a PostgreSQL restart the rollback on the
         * dead connection fails too ("Connection is closed", no SQLSTATE) and used to replace the real cause (57P01),
         * so the worker could not tell a store outage from a broken shard.
         */
        private void rollbackKeeping(Exception e) {
            try {
                c.rollback();
            } catch (SQLException r) {
                e.addSuppressed(r);
            }
        }

        private Map<String, WriteRule.Stored> currentRows() throws SQLException {
            Map<String, WriteRule.Stored> rows = new HashMap<>();
            current.setArray(1, c.createArrayOf("text", pending.stream().map(RecomputedEntitlement::userId).toArray()));
            try (ResultSet rs = current.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getString(1), new WriteRule.Stored(rs.getBoolean(2), rs.getString(3), rs.getLong(4),
                            rs.getObject(5, Long.class)));
                }
            }
            return rows;
        }
    }
}

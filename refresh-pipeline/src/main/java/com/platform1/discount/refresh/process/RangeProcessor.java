package com.platform1.discount.refresh.process;

import com.platform1.discount.refresh.compute.EntitlementRecompute;
import com.platform1.discount.refresh.compute.RecomputedEntitlement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import javax.sql.DataSource;

/**
 * Recomputes and writes the entitlements of the users in ONE key range, {@code startKey <= user_id < endKey}
 * (null = unbounded): the pipeline's unit of work (a shard). One streaming read of the range's orders in key order,
 * one fold per user ({@link EntitlementRecompute}), upserts in batches.
 *
 * <p>The write rules are the old job's (it stays frozen as the measured baseline, so they are not shared code): the
 * version guard keeps a stored row that is newer than the history, and every batch transaction first runs the
 * caller's {@link BatchGuard} (a worker's lease), then re-reads the write strategy {@code FOR SHARE} and stops unless
 * it is OLD_ONLY. Phase 5 changes these writes (cycle stamping).
 */
public final class RangeProcessor implements RangeWork {

    static final String UPSERT_SQL = """
            INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE SET
                first_order_eligible = EXCLUDED.first_order_eligible,
                repeat_tier = EXCLUDED.repeat_tier,
                version = EXCLUDED.version,
                updated_at = EXCLUDED.updated_at
            WHERE entitlements.version <= EXCLUDED.version""";
    private static final String STRATEGY_SQL =
            "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy' FOR SHARE";

    private final DataSource dataSource;
    private final ProcessProperties properties;
    private final Clock clock;

    public RangeProcessor(DataSource dataSource, ProcessProperties properties, Clock clock) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * @param guard runs first in every write-batch transaction (the worker's lease check), before the strategy check
     * @throws RefreshRefusedException if the write strategy is (or becomes) anything but OLD_ONLY
     */
    @Override
    public RangeResult process(String startKey, String endKey, BatchGuard guard) {
        long start = System.nanoTime();
        try (Connection read = dataSource.getConnection(); Connection write = dataSource.getConnection()) {
            write.setAutoCommit(false);
            read.setAutoCommit(false);   // a cursor (fetchSize) streams only inside a transaction
            read.setReadOnly(true);
            Batch batch = new Batch(write, guard);
            long users = 0;
            long orders = 0;
            try (PreparedStatement q = read.prepareStatement(readSql(startKey, endKey))) {
                int i = 1;
                if (startKey != null) {
                    q.setString(i++, startKey);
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
            return new RangeResult(users, orders, batch.written, batch.skipped, batch.nanos, System.nanoTime() - start);
        } catch (SQLException e) {
            throw new IllegalStateException("range [" + startKey + ", " + endKey + ") failed: " + e.getMessage(), e);
        }
    }

    /** Four fixed statements (no "? IS NULL OR" predicates, which can hide the index from a generic plan). */
    static String readSql(String startKey, String endKey) {
        String where = startKey == null && endKey == null ? ""
                : startKey == null ? " WHERE user_id < ?"
                : endKey == null ? " WHERE user_id >= ?"
                : " WHERE user_id >= ? AND user_id < ?";
        return "SELECT user_id, status, state_version FROM refresh.order_history" + where + " ORDER BY user_id, order_seq";
    }

    private final class Batch {

        private final Connection c;
        private final BatchGuard guard;
        private final PreparedStatement upsert;
        private int pending;
        long written;
        long skipped;
        long nanos;

        Batch(Connection c, BatchGuard guard) throws SQLException {
            this.c = c;
            this.guard = guard;
            this.upsert = c.prepareStatement(UPSERT_SQL);
        }

        void add(RecomputedEntitlement e) throws SQLException {
            upsert.setString(1, e.userId());
            upsert.setBoolean(2, e.firstOrderEligible());
            upsert.setString(3, e.repeatTier());
            upsert.setLong(4, e.version());
            upsert.setTimestamp(5, Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)));
            upsert.addBatch();
            if (++pending >= properties.batchSize()) {
                flush();
            }
        }

        void flush() throws SQLException {
            if (pending == 0) {
                return;
            }
            long t = System.nanoTime();
            try {
                guard.check(c);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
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
            for (int n : upsert.executeBatch()) {
                if (n == 0) {
                    skipped++;
                } else {
                    written++;
                }
            }
            c.commit();
            pending = 0;
            nanos += System.nanoTime() - t;
        }
    }
}

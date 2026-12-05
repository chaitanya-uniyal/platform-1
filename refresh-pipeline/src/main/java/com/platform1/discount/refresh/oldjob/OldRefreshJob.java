package com.platform1.discount.refresh.oldjob;

import com.platform1.discount.refresh.compute.EntitlementRecompute;
import com.platform1.discount.refresh.compute.RecomputedEntitlement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The OLD refresh job, kept as the baseline the pipeline replaces (and, in the plan, as a fallback for a few cycles).
 * It is what a job "designed for 5 million users" typically looks like, with the plan's three flaws on purpose:
 * <ol>
 *   <li>ONE pass, one thread: one query streams the whole order history in key order, so its run time grows with the
 *       user count and nothing can be added to make it faster;</li>
 *   <li>NO checkpoint: progress exists only in the log, so a run that dies at 80% starts again from the first user;</li>
 *   <li>NO rate limit: it writes as fast as the store accepts, competing with the live service for the same store.</li>
 * </ol>
 * It is correct otherwise: a stored row with a higher version than the history is left alone (the event path wrote
 * it later), it writes only while PostgreSQL alone is the entitlement store (write strategy OLD_ONLY, re-checked
 * under a share lock in every batch transaction), and two runs cannot overlap (an advisory lock).
 */
public final class OldRefreshJob {

    private static final Logger log = LoggerFactory.getLogger(OldRefreshJob.class);

    /** Session-level advisory lock: held for the whole run, released when the job's connection closes. */
    static final long LOCK_KEY = 0x5EF2_0001L;
    static final String READ_SQL =
            "SELECT user_id, status, state_version FROM refresh.order_history ORDER BY user_id, order_seq";
    /** The version guard: an equal version is rewritten (same history, maybe new rules), a newer stored row is kept. */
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
    private final OldJobProperties properties;
    private final Clock clock;

    public OldRefreshJob(DataSource dataSource, OldJobProperties properties, Clock clock) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
    }

    /** @throws OldJobRefusedException if another run holds the lock or the write strategy is not OLD_ONLY */
    public OldJobReport run() {
        long start = System.nanoTime();
        try (Connection read = dataSource.getConnection(); Connection write = dataSource.getConnection()) {
            lockOrRefuse(write);
            try {
                return pass(read, write, start);
            } finally {
                unlock(write);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("old job failed: " + e.getMessage()
                    + " (no checkpoint: the next run starts again from the first user)", e);
        }
    }

    private OldJobReport pass(Connection read, Connection write, long start) throws SQLException {
        write.setAutoCommit(false);
        read.setAutoCommit(false);   // pgjdbc streams with a cursor (fetchSize) only inside a transaction
        read.setReadOnly(true);
        Batch batch = new Batch(write);
        batch.checkStrategy();       // refuse before reading anything
        write.commit();
        long users = 0;
        long orders = 0;
        try (PreparedStatement q = read.prepareStatement(READ_SQL)) {
            q.setFetchSize(properties.fetchSize());
            try (ResultSet rs = q.executeQuery()) {
                EntitlementRecompute current = null;
                while (rs.next()) {
                    String userId = rs.getString(1);
                    if (current == null || !current.userId().equals(userId)) {
                        if (current != null) {
                            batch.add(current.result());
                            if (++users % properties.progressEveryUsers() == 0) {
                                progress(users, orders, batch, start, userId);
                            }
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
        return new OldJobReport(users, orders, batch.written, batch.skipped, Duration.ofNanos(System.nanoTime() - start));
    }

    private static void progress(long users, long orders, Batch batch, long start, String atUser) {
        long ms = Math.max(1, (System.nanoTime() - start) / 1_000_000);
        log.info("old-job: {} users ({} users/s), {} orders read, {} written, {} skipped newer, at {}",
                users, users * 1000 / ms, orders, batch.written, batch.skipped, atUser);
    }

    private static void lockOrRefuse(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            s.setLong(1, LOCK_KEY);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new OldJobRefusedException("another old-job run holds the lock on this database");
                }
            }
        }
    }

    private static void unlock(Connection c) {
        try {
            if (!c.getAutoCommit()) {
                c.rollback();   // a failed batch leaves the transaction aborted; the unlock needs a usable one
            }
            try (PreparedStatement s = c.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                s.setLong(1, LOCK_KEY);
                s.execute();
            }
            if (!c.getAutoCommit()) {
                c.commit();
            }
        } catch (SQLException e) {
            log.warn("could not release the old-job lock (it ends with the connection): {}", e.getMessage());
        }
    }

    /** Upserts in batches; each batch is one transaction that first re-checks the write strategy under a share lock. */
    private final class Batch {

        private final Connection c;
        private final PreparedStatement upsert;
        private int pending;
        long written;
        long skipped;

        Batch(Connection c) throws SQLException {
            this.c = c;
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
            checkStrategy();   // FOR SHARE: a strategy switch waits for this batch, and the next batch sees it
            for (int n : upsert.executeBatch()) {
                if (n == 0) {
                    skipped++;
                } else {
                    written++;
                }
            }
            c.commit();
            pending = 0;
        }

        void checkStrategy() throws SQLException {
            try (PreparedStatement s = c.prepareStatement(STRATEGY_SQL); ResultSet rs = s.executeQuery()) {
                String strategy = rs.next() ? rs.getString(1) : null;
                if (!"OLD_ONLY".equals(strategy)) {
                    c.rollback();
                    throw new OldJobRefusedException("entitlement-write-strategy is " + strategy + ", not OLD_ONLY: the "
                            + "old job writes PostgreSQL only and would leave ScyllaDB behind; " + written
                            + " rows were written before this batch");
                }
            }
        }
    }
}

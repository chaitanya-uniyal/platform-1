package com.platform1.discount.migration.seed;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.function.Function;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes a synthetic population into {@code entitlements} and {@code known_users} with PostgreSQL's COPY protocol
 * (rows streamed as CSV; far less per-row overhead than INSERT statements).
 *
 * <p>Everything happens in ONE transaction: an optional delete of the previous synthetic population, both COPYs, the
 * commit. A reader therefore sees the old population or the new one, never a mix, and a failure part-way leaves the
 * database as it was. Only rows with the synthetic prefix ({@value SyntheticPopulation#ID_PREFIX}) are ever deleted.
 */
public final class EntitlementSeeder {

    private static final Logger log = LoggerFactory.getLogger(EntitlementSeeder.class);

    /** Key of the transaction-scoped advisory lock that keeps two seeds from running at once. */
    static final long LOCK_KEY = 0x5EED_0001L;
    static final long PROGRESS_EVERY = 1_000_000;
    private static final int BUFFER_CHARS = 1 << 20;
    private static final String PREFIX_PATTERN = SyntheticPopulation.ID_PREFIX + "%";

    private final DataSource dataSource;

    public EntitlementSeeder(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * @param users   the population, iterated twice (once per table)
     * @param replace false refuses to run if synthetic rows already exist; true deletes them first
     * @throws SeedRefusedException if the schema is missing, rows exist and replace is false, or another seed runs
     */
    public SeedReport seed(Iterable<SyntheticUser> users, boolean replace) {
        long start = System.nanoTime();
        long deleted;
        long entitlements;
        long knownUsers;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                requireSchema(c);
                lockOrRefuse(c);
                deleted = replace ? deleteExisting(c) : refuseIfExisting(c);
                entitlements = copy(c, users, "entitlements",
                        "COPY entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) FROM STDIN (FORMAT csv)",
                        u -> u.userId() + ',' + u.firstOrderEligible() + ',' + u.repeatTier() + ',' + u.version() + ',' + u.updatedAt());
                knownUsers = copy(c, users, "known_users",
                        "COPY known_users (user_id, created_at) FROM STDIN (FORMAT csv)",
                        u -> u.userId() + ',' + u.registeredAt());
                c.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);   // keep the original cause; the server aborts the transaction anyway
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("seed failed and was rolled back: " + e.getMessage(), e);
        }
        Duration copyTime = Duration.ofNanos(System.nanoTime() - start);
        long vacuumStart = System.nanoTime();
        vacuumAnalyze();
        return new SeedReport(deleted, entitlements, knownUsers, copyTime, Duration.ofNanos(System.nanoTime() - vacuumStart));
    }

    private static void requireSchema(Connection c) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT to_regclass('entitlements') IS NOT NULL AND to_regclass('known_users') IS NOT NULL")) {
            rs.next();
            if (!rs.getBoolean(1)) {
                throw new SeedRefusedException("tables entitlements and known_users do not exist: discount-service owns "
                        + "the schema, so start it once against this database (Flyway migrates on start), then seed");
            }
        }
    }

    private static void lockOrRefuse(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
            s.setLong(1, LOCK_KEY);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new SeedRefusedException("another seed holds the seed lock on this database; wait for it to finish");
                }
            }
        }
    }

    private static long refuseIfExisting(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM entitlements WHERE user_id LIKE ?) "
                        + "OR EXISTS (SELECT 1 FROM known_users WHERE user_id LIKE ?)")) {
            s.setString(1, PREFIX_PATTERN);
            s.setString(2, PREFIX_PATTERN);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (rs.getBoolean(1)) {
                    throw new SeedRefusedException("synthetic users (" + PREFIX_PATTERN + ") already exist; "
                            + "pass --seed.replace=true to delete and rewrite them in one transaction");
                }
            }
        }
        return 0;
    }

    /**
     * Removes the existing synthetic users. If the tables hold ONLY synthetic users, {@code TRUNCATE}: transactional in
     * PostgreSQL (a failed seed rolls it back like a DELETE), and it gives the space back at once. A DELETE leaves
     * every old row as a dead tuple whose space this transaction cannot reuse, so a replace doubled both tables until
     * a {@code VACUUM FULL} (I2 Phase 1 open issue). With other users present, only the synthetic rows are deleted.
     * Nothing references these tables, so the truncate cascades nowhere.
     */
    private static long deleteExisting(Connection c) throws SQLException {
        if (!hasOtherUsers(c)) {
            long deleted;
            try (Statement s = c.createStatement()) {
                try (ResultSet rs = s.executeQuery("SELECT count(*) FROM entitlements")) {
                    rs.next();
                    deleted = rs.getLong(1);
                }
                s.execute("TRUNCATE entitlements, known_users");
            }
            log.info("replace: only synthetic users present, truncated both tables ({} entitlements)", deleted);
            return deleted;
        }
        long deleted;
        try (PreparedStatement e = c.prepareStatement("DELETE FROM entitlements WHERE user_id LIKE ?");
             PreparedStatement k = c.prepareStatement("DELETE FROM known_users WHERE user_id LIKE ?")) {
            e.setString(1, PREFIX_PATTERN);
            deleted = e.executeLargeUpdate();
            k.setString(1, PREFIX_PATTERN);
            long deletedKnown = k.executeLargeUpdate();
            log.info("replace: other users present, deleted {} entitlements and {} known_users rows (the tables keep the "
                    + "dead rows' space until VACUUM FULL)", deleted, deletedKnown);
        }
        return deleted;
    }

    private static boolean hasOtherUsers(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM entitlements WHERE user_id NOT LIKE ?) "
                        + "OR EXISTS (SELECT 1 FROM known_users WHERE user_id NOT LIKE ?)")) {
            s.setString(1, PREFIX_PATTERN);
            s.setString(2, PREFIX_PATTERN);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static long copy(Connection c, Iterable<SyntheticUser> users, String table, String sql,
                             Function<SyntheticUser, String> csvRow) throws SQLException {
        CopyIn in = c.unwrap(PGConnection.class).getCopyAPI().copyIn(sql);
        try {
            StringBuilder buffer = new StringBuilder(BUFFER_CHARS + 256);
            long rows = 0;
            long started = System.nanoTime();
            for (SyntheticUser u : users) {
                buffer.append(csvRow.apply(u)).append('\n');
                if (buffer.length() >= BUFFER_CHARS) {
                    flush(in, buffer);
                }
                if (++rows % PROGRESS_EVERY == 0) {
                    long ms = Math.max(1, (System.nanoTime() - started) / 1_000_000);
                    log.info("{}: {} rows copied ({} rows/s)", table, rows, rows * 1000 / ms);
                }
            }
            flush(in, buffer);
            long copied = in.endCopy();
            log.info("{}: COPY done, {} rows", table, copied);
            return copied;
        } finally {
            if (in.isActive()) {
                in.cancelCopy();
            }
        }
    }

    private static void flush(CopyIn in, StringBuilder buffer) throws SQLException {
        byte[] bytes = buffer.toString().getBytes(StandardCharsets.UTF_8);
        in.writeToCopy(bytes, 0, bytes.length);
        buffer.setLength(0);
    }

    /** Outside the transaction (VACUUM cannot run inside one). */
    private void vacuumAnalyze() {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(true);
            s.execute("VACUUM (ANALYZE) entitlements, known_users");
        } catch (SQLException e) {
            // The data is committed; stale statistics only slow queries until autovacuum runs. Say so, do not fail.
            log.warn("VACUUM ANALYZE after the seed failed (the seed itself is committed): {}", e.getMessage());
        }
    }
}

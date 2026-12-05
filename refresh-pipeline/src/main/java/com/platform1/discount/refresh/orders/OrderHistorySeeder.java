package com.platform1.discount.refresh.orders;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes the SYNTHETIC order history of a population into {@code refresh.order_history} with PostgreSQL's COPY
 * protocol, in ONE transaction: a reader sees the old history or the new one, never a mix, and a failure part-way
 * leaves the table as it was.
 *
 * <p>Rows are streamed in primary-key order (users by user_id, then order_seq), so every index insertion lands on the
 * right-most leaf page: the index grows like an append, without the random page splits of unsorted input.
 *
 * <p>Before writing, it checks that {@code known_users} holds THIS population (same parameters, seed and as-of): the
 * user count, and the registration time of {@value #FINGERPRINT_SAMPLES} users spread over the ranks. A history
 * generated for other parameters would belong to users that do not exist, or contradict their entitlements.
 */
public final class OrderHistorySeeder {

    private static final Logger log = LoggerFactory.getLogger(OrderHistorySeeder.class);

    /** Key of the transaction-scoped advisory lock that keeps two order seeds from running at once. */
    static final long LOCK_KEY = 0x5EED_0002L;
    static final int FINGERPRINT_SAMPLES = 100;
    static final long PROGRESS_EVERY = 2_000_000;
    private static final int BUFFER_CHARS = 1 << 20;
    private static final String COPY_SQL =
            "COPY refresh.order_history (user_id, order_seq, status, placed_at, state_version) FROM STDIN (FORMAT csv)";

    private final DataSource dataSource;

    public OrderHistorySeeder(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Seeds the history {@link OrderHistoryModel} gives each user. */
    public OrderSeedReport seed(SyntheticPopulation population, boolean replace) {
        return seed(population, OrderHistoryModel::orders, replace);
    }

    /**
     * @param history the orders of one user (a seam for tests; production passes {@link OrderHistoryModel#orders})
     * @throws OrderSeedRefusedException if the tables are missing, known_users is another population, a history
     *                                   exists and replace is false, or another order seed runs
     */
    OrderSeedReport seed(SyntheticPopulation population, Function<SyntheticUser, Stream<SyntheticOrder>> history,
                         boolean replace) {
        long start = System.nanoTime();
        long replaced;
        long orders;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                requireSchema(c);
                lockOrRefuse(c);
                requirePopulation(c, population);
                replaced = replace ? truncate(c) : refuseIfExisting(c);
                orders = copy(c, population, history);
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
            throw new IllegalStateException("order seed failed and was rolled back: " + e.getMessage(), e);
        }
        Duration copyTime = Duration.ofNanos(System.nanoTime() - start);
        long vacuumStart = System.nanoTime();
        vacuumAnalyze();
        return new OrderSeedReport(population.size(), orders, replaced, copyTime,
                Duration.ofNanos(System.nanoTime() - vacuumStart));
    }

    private static void requireSchema(Connection c) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT to_regclass('refresh.order_history') IS NOT NULL, "
                     + "to_regclass('public.known_users') IS NOT NULL")) {
            rs.next();
            if (!rs.getBoolean(1)) {
                throw new OrderSeedRefusedException("table refresh.order_history does not exist: refresh-pipeline's "
                        + "Flyway creates it at start-up; check spring.flyway.* and the start-up log");
            }
            if (!rs.getBoolean(2)) {
                throw new OrderSeedRefusedException("table known_users does not exist: start discount-service once "
                        + "(it owns that schema), then seed the population with migration-toolkit's seed");
            }
        }
    }

    private static void lockOrRefuse(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
            s.setLong(1, LOCK_KEY);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new OrderSeedRefusedException("another order seed holds the lock on this database; wait for it");
                }
            }
        }
    }

    /** The user count, then the registration time of sampled users, must be this population's. */
    static void requirePopulation(Connection c, SyntheticPopulation population) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT count(*) FROM known_users WHERE user_id LIKE ?")) {
            s.setString(1, SyntheticPopulation.ID_PREFIX + "%");
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (rs.getLong(1) != population.size()) {
                    throw new OrderSeedRefusedException("known_users holds " + rs.getLong(1) + " synthetic users, the "
                            + "population has " + population.size() + ": check --seed.users and the other seed.* values");
                }
            }
        }
        Map<String, Instant> expected = new HashMap<>();
        for (int rank : sampleRanks(population.size())) {
            SyntheticUser u = population.user(rank);
            expected.put(u.userId(), u.registeredAt());
        }
        Map<String, Instant> actual = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement("SELECT user_id, created_at FROM known_users WHERE user_id = ANY (?)")) {
            Array ids = c.createArrayOf("text", expected.keySet().toArray());
            s.setArray(1, ids);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    actual.put(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant());
                }
            }
        }
        for (Map.Entry<String, Instant> e : expected.entrySet()) {
            Instant found = actual.get(e.getKey());
            if (!e.getValue().equals(found)) {
                throw new OrderSeedRefusedException("known_users is not this population: " + e.getKey()
                        + " registered at " + found + ", the model says " + e.getValue()
                        + "; use the seed.* values (random-seed, as-of, ...) the toolkit's seed used");
            }
        }
    }

    /** The first ranks (the heaviest users), the last, and evenly spaced ones between: at most 100 distinct ranks. */
    static TreeSet<Integer> sampleRanks(int size) {
        TreeSet<Integer> ranks = new TreeSet<>();
        for (int j = 0; j < FINGERPRINT_SAMPLES - 1; j++) {
            ranks.add((int) (1 + (long) j * size / (FINGERPRINT_SAMPLES - 1)));
        }
        ranks.add(size);
        return ranks;
    }

    private static long refuseIfExisting(Connection c) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT EXISTS (SELECT 1 FROM refresh.order_history)")) {
            rs.next();
            if (rs.getBoolean(1)) {
                throw new OrderSeedRefusedException("refresh.order_history already has rows; pass --seed.replace=true "
                        + "to replace them in one transaction");
            }
        }
        return 0;
    }

    /**
     * The table holds only the synthetic history, so a replace empties it with TRUNCATE: transactional in PostgreSQL
     * (a failed seed rolls it back) and it frees the space at once, where a DELETE would leave every old row as a dead
     * tuple until VACUUM (the I2 Phase 1 lesson: a DELETE-based replace doubled the table).
     */
    private static long truncate(Connection c) throws SQLException {
        long rows;
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM refresh.order_history")) {
                rs.next();
                rows = rs.getLong(1);
            }
            s.execute("TRUNCATE refresh.order_history");
        }
        log.info("replace: truncated refresh.order_history ({} rows)", rows);
        return rows;
    }

    private static long copy(Connection c, SyntheticPopulation population,
                             Function<SyntheticUser, Stream<SyntheticOrder>> history) throws SQLException {
        CopyIn in = c.unwrap(PGConnection.class).getCopyAPI().copyIn(COPY_SQL);
        try {
            StringBuilder buffer = new StringBuilder(BUFFER_CHARS + 256);
            long rows = 0;
            long nextProgress = PROGRESS_EVERY;
            long started = System.nanoTime();
            for (SyntheticUser user : population) {
                for (SyntheticOrder o : (Iterable<SyntheticOrder>) history.apply(user)::iterator) {
                    buffer.append(o.userId()).append(',').append(o.orderSeq()).append(',').append(o.status())
                            .append(',').append(o.placedAt()).append(',').append(o.stateVersion()).append('\n');
                    if (buffer.length() >= BUFFER_CHARS) {
                        flush(in, buffer);
                    }
                    rows++;
                }
                if (rows >= nextProgress) {
                    long ms = Math.max(1, (System.nanoTime() - started) / 1_000_000);
                    log.info("order_history: {} rows copied ({} rows/s)", rows, rows * 1000 / ms);
                    nextProgress = (rows / PROGRESS_EVERY + 1) * PROGRESS_EVERY;   // one user can cross several steps
                }
            }
            flush(in, buffer);
            long copied = in.endCopy();
            log.info("order_history: COPY done, {} rows", copied);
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
            s.execute("VACUUM (ANALYZE) refresh.order_history");
        } catch (SQLException e) {
            // The data is committed; stale statistics only slow queries until autovacuum runs. Say so, do not fail.
            log.warn("VACUUM ANALYZE after the order seed failed (the seed itself is committed): {}", e.getMessage());
        }
    }
}

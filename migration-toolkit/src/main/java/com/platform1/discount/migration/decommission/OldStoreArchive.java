package com.platform1.discount.migration.decommission;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Plan step 8, "stop writes to the old store, keep a snapshot for a defined period, then delete", for PostgreSQL's
 * {@code entitlements} once ScyllaDB is the only store written (NEW_ONLY). The database decides what is allowed
 * (Flyway V14: {@code old_store_snapshots}, {@code old_store_state}, the TRUNCATE guard); this class does the file work
 * and checks the same preconditions first, so a refusal comes before minutes of copying.
 * <ol>
 *   <li>{@link #snapshot()}: one REPEATABLE READ transaction streams the rows (COPY, gzip CSV) to a file, fsyncs it,
 *       reads the file back into a temporary table and proves it equal to the table, then records it. A row in
 *       {@code old_store_snapshots} therefore always means "this file restores to the table".</li>
 *   <li>{@link #delete()}: with the snapshot named, its file unchanged, the table locked, and the file proven equal to
 *       the table again (anything written since the snapshot refuses): TRUNCATE. From then on the strategy cannot
 *       leave NEW_ONLY (V14) until a restore.</li>
 *   <li>{@link #restore()}: the way back while the snapshot is kept: COPY it back, then the database lets the strategy
 *       move again. PostgreSQL then holds the snapshot's state, older than ScyllaDB: still "behind" (V14) until
 *       reconcile and a parity-scan PASS.</li>
 *   <li>{@link #purge()}: after the snapshot's retention (the database refuses earlier), the file is deleted. If it
 *       backed a deletion, there is no way back any more: the end of the migration.</li>
 * </ol>
 */
@Component
public class OldStoreArchive {

    private static final Logger log = LoggerFactory.getLogger(OldStoreArchive.class);
    static final String COLUMNS = "user_id, first_order_eligible, repeat_tier, version, updated_at";
    private static final String CHECK_VIOLATION = "23514";
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC);

    private final DataSource dataSource;
    private final DecommissionProperties properties;
    private final Clock clock;

    public OldStoreArchive(DataSource dataSource, DecommissionProperties properties, Clock clock) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
    }

    /** A recorded snapshot (a row of {@code old_store_snapshots}). */
    record Snapshot(long id, Path location, long rows, String sha256, OffsetDateTime retainUntil) {
    }

    /**
     * The file against the table: {@code fileRows} loaded, {@code tableRows} in the table, {@code onlyInTable} rows
     * of the table missing from the file ({@code EXCEPT ALL}, duplicates counted). Equal counts and nothing only in
     * the table means equal multisets, so the reverse difference need not be computed.
     */
    record Comparison(long fileRows, long tableRows, long onlyInTable) {
        boolean equal() {
            return fileRows == tableRows && onlyInTable == 0;
        }
    }

    /** {@code decommission-snapshot}. @return the RESULT line */
    public String snapshot() {
        Path dir = properties.snapshotDir().toAbsolutePath();
        Path file = dir.resolve("entitlements-" + FILE_TIME.format(clock.instant()) + ".csv.gz");
        Path partial = file.resolveSibling(file.getFileName() + ".partial");
        long started = System.nanoTime();
        try {
            return inTransaction(Connection.TRANSACTION_REPEATABLE_READ, c -> {
                execute(c, "SET LOCAL TimeZone = 'UTC'");
                requireStrategy(c, "NEW_ONLY", "a snapshot holds PostgreSQL's final state only once nothing writes it");
                CopyManager copy = c.unwrap(PGConnection.class).getCopyAPI();
                Files.createDirectories(dir);
                try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                        Files.newOutputStream(partial, StandardOpenOption.CREATE_NEW)), 1 << 16)) {
                    copy.copyOut("COPY (SELECT " + COLUMNS + " FROM entitlements ORDER BY user_id) TO STDOUT (FORMAT csv)", out);
                }
                try (FileChannel ch = FileChannel.open(partial, StandardOpenOption.WRITE)) {
                    ch.force(true);                               // on disk before it is recorded as the way back
                }
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE);
                long written = System.nanoTime();

                // Read the FILE back (not the stream that wrote it) and compare it with the table in the same snapshot.
                Comparison k = compareWithTable(c, copy, file);
                if (!k.equal()) {
                    throw new IllegalStateException("the snapshot file does not restore to the table: " + k);
                }
                String sha = sha256(file);
                long bytes = Files.size(file);
                try (PreparedStatement s = c.prepareStatement("INSERT INTO old_store_snapshots (taken_at, location, row_count, "
                        + "max_version, sha256, bytes, retain_until) VALUES (now(), ?, ?, (SELECT max(version) FROM entitlements), "
                        + "?, ?, now()) RETURNING snapshot_id, retain_until, max_version")) {
                    s.setString(1, file.toString());
                    s.setLong(2, k.tableRows());
                    s.setString(3, sha);
                    s.setLong(4, bytes);
                    try (ResultSet rs = s.executeQuery()) {
                        rs.next();
                        return String.format("RESULT decommission-snapshot snapshot=%d rows=%d maxVersion=%s bytes=%d sha256=%s "
                                        + "file=%s retainUntil=%s writeMs=%d verifyMs=%d", rs.getLong(1), k.tableRows(),
                                rs.getObject(3, Long.class), bytes, sha, file, rs.getObject(2, OffsetDateTime.class),
                                (written - started) / 1_000_000, (System.nanoTime() - written) / 1_000_000);
                    }
                }
            });
        } catch (RuntimeException e) {
            deleteQuietly(partial);
            deleteQuietly(file);
            throw e;
        }
    }

    /** {@code decommission-delete}. @return the RESULT line */
    public String delete() {
        long id = properties.requiredSnapshotId("decommission-delete");
        long started = System.nanoTime();
        return inTransaction(Connection.TRANSACTION_READ_COMMITTED, c -> {
            Snapshot s = load(c, id);
            verifyFile(s);                                        // hashing first: no lock held yet
            execute(c, "SET LOCAL TimeZone = 'UTC'");
            execute(c, "SET LOCAL lock_timeout = '10s'");
            execute(c, "LOCK TABLE entitlements IN ACCESS EXCLUSIVE MODE");
            requireStrategy(c, "NEW_ONLY", "PostgreSQL is still written");
            long newest = count(c, "SELECT coalesce((SELECT snapshot_id FROM old_store_snapshots WHERE purged_at IS NULL "
                    + "AND taken_at >= (SELECT behind_since FROM old_store_state) ORDER BY taken_at DESC, snapshot_id DESC LIMIT 1), 0)");
            if (newest != id) {
                throw new DecommissionRefusedException("snapshot " + id + " is not the newest snapshot taken since PostgreSQL stopped "
                        + "being written (that is " + newest + ")");
            }
            Comparison k = compareWithTable(c, c.unwrap(PGConnection.class).getCopyAPI(), s.location());
            if (!k.equal()) {
                throw new DecommissionRefusedException("entitlements changed after snapshot " + id + " (" + k + "); take a new snapshot");
            }
            execute(c, "TRUNCATE entitlements");                  // V14's guard records the deletion
            return String.format("RESULT decommission-delete snapshot=%d rowsDeleted=%d keptUntil=%s ms=%d", id, k.tableRows(),
                    s.retainUntil(), (System.nanoTime() - started) / 1_000_000);
        });
    }

    /** {@code decommission-restore}. @return the RESULT line */
    public String restore() {
        long started = System.nanoTime();
        return inTransaction(Connection.TRANSACTION_READ_COMMITTED, c -> {
            Long deleted;
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT deleted_snapshot FROM old_store_state FOR UPDATE")) {   // V14 keeps exactly one row
                rs.next();
                deleted = rs.getObject(1, Long.class);
            }
            if (deleted == null) {
                throw new DecommissionRefusedException("PostgreSQL's entitlements are not deleted: nothing to restore");
            }
            Snapshot s = load(c, deleted);
            verifyFile(s);
            execute(c, "SET LOCAL TimeZone = 'UTC'");
            execute(c, "SET LOCAL lock_timeout = '10s'");
            execute(c, "LOCK TABLE entitlements IN ACCESS EXCLUSIVE MODE");
            long present = count(c, "SELECT count(*) FROM entitlements");
            if (present != 0) {
                throw new DecommissionRefusedException("entitlements holds " + present + " rows since the deletion; a restore needs it empty");
            }
            long loaded = copyIn(c.unwrap(PGConnection.class).getCopyAPI(), "entitlements", s.location());
            execute(c, "UPDATE old_store_state SET deleted_at = NULL, deleted_snapshot = NULL");   // V14 checks the count
            return String.format("RESULT decommission-restore snapshot=%d rows=%d ms=%d next=\"DUAL_NEW_PRIMARY, reconcile "
                    + "--reconcile.repair=true, parity-scan; reads may leave 100%% after a PASS\"", s.id(), loaded,
                    (System.nanoTime() - started) / 1_000_000);
        });
    }

    /** {@code decommission-purge}. @return the RESULT line */
    public String purge() {
        long id = properties.requiredSnapshotId("decommission-purge");
        return inTransaction(Connection.TRANSACTION_READ_COMMITTED, c -> {
            Snapshot s = load(c, id);
            execute(c, "UPDATE old_store_snapshots SET purged_at = now() WHERE snapshot_id = " + id);   // V14: not before retain_until
            boolean backsDeletion = count(c, "SELECT count(*) FROM old_store_state WHERE deleted_snapshot = " + id) > 0;
            // The file goes before the commit: if the commit then fails, the row still says "kept" while the file is gone,
            // and a restore refuses (missing file) instead of trusting it. The other order could leave a file nobody owns.
            Files.deleteIfExists(s.location());
            if (backsDeletion) {
                log.warn("snapshot {} held the deleted entitlements: there is no way back to PostgreSQL any more", id);
            }
            return String.format("RESULT decommission-purge snapshot=%d file=%s backedDeletion=%s", id, s.location(), backsDeletion);
        });
    }

    private static Snapshot load(Connection c, long id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT snapshot_id, location, row_count, sha256, retain_until, purged_at "
                + "FROM old_store_snapshots WHERE snapshot_id = ?")) {
            s.setLong(1, id);
            try (ResultSet rs = s.executeQuery()) {
                if (!rs.next()) {
                    throw new DecommissionRefusedException("no snapshot " + id);
                }
                OffsetDateTime purgedAt = rs.getObject(6, OffsetDateTime.class);
                if (purgedAt != null) {
                    throw new DecommissionRefusedException("snapshot " + id + " was purged at " + purgedAt);
                }
                return new Snapshot(rs.getLong(1), Path.of(rs.getString(2)), rs.getLong(3), rs.getString(4),
                        rs.getObject(5, OffsetDateTime.class));
            }
        }
    }

    /** The file must still be the one recorded: present, same SHA-256. */
    private static void verifyFile(Snapshot s) throws IOException {
        if (!Files.isRegularFile(s.location())) {
            throw new DecommissionRefusedException("snapshot " + s.id() + "'s file is missing: " + s.location());
        }
        if (!sha256(s.location()).equals(s.sha256())) {
            throw new DecommissionRefusedException("snapshot " + s.id() + "'s file changed since it was recorded: " + s.location());
        }
    }

    /** Loads the file into a temporary table (dropped at commit) and compares it with {@code entitlements}. */
    private static Comparison compareWithTable(Connection c, CopyManager copy, Path file) throws SQLException, IOException {
        execute(c, "CREATE TEMP TABLE snapshot_check (LIKE entitlements) ON COMMIT DROP");
        long fileRows = copyIn(copy, "snapshot_check", file);
        long tableRows = count(c, "SELECT count(*) FROM entitlements");
        long onlyInTable = count(c, "SELECT count(*) FROM (SELECT " + COLUMNS + " FROM entitlements EXCEPT ALL SELECT "
                + COLUMNS + " FROM snapshot_check) d");
        return new Comparison(fileRows, tableRows, onlyInTable);
    }

    private static void requireStrategy(Connection c, String expected, String why) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'")) {
            rs.next();                                            // V14: the row cannot be deleted
            String strategy = rs.getString(1);
            if (!expected.equals(strategy)) {
                throw new DecommissionRefusedException("the write strategy is " + strategy + ", not " + expected + ": " + why);
            }
        }
    }

    private static long copyIn(CopyManager copy, String table, Path file) throws SQLException, IOException {
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)), 1 << 16)) {
            return copy.copyIn("COPY " + table + " (" + COLUMNS + ") FROM STDIN (FORMAT csv)", in);
        }
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
        try (InputStream in = new DigestInputStream(new BufferedInputStream(Files.newInputStream(file)), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.warn("could not delete {}: {}", p, e.getMessage());
        }
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection c) throws SQLException, IOException;
    }

    /**
     * One transaction; rolled back on any failure. A guard's refusal ({@code check_violation}, V14) becomes a
     * {@link DecommissionRefusedException} with the guard's message.
     */
    private <T> T inTransaction(int isolation, Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            c.setTransactionIsolation(isolation);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | IOException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw translate(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A V14 guard's refusal keeps the guard's own words; anything else is a failure. */
    static RuntimeException translate(SQLException e) {
        if (!CHECK_VIOLATION.equals(e.getSQLState())) {
            return new IllegalStateException(e.getMessage(), e);
        }
        String message = e.getMessage();
        if (e instanceof PSQLException p && p.getServerErrorMessage() != null) {
            message = p.getServerErrorMessage().getMessage();
        }
        return new DecommissionRefusedException(message);
    }
}

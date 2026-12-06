package com.platform1.discount.migration.decommission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.MigrationToolkitApplication;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.ToolkitCommand;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Plan step 8 end to end against a real PostgreSQL with discount-service's schema (Flyway V14): the commands and the
 * database's rules together. A fresh database per test: purging the snapshot of a deleted store is final by design.
 * ScyllaDB is pointed at an address where nothing listens: decommissioning PostgreSQL must not need it.
 */
class DecommissionIT {

    static final int USERS = 1_000;

    PostgreSQLContainer<?> postgres;
    JdbcClient jdbc;
    @TempDir Path dir;

    @BeforeEach
    void start() {
        postgres = TestDatabase.startMigrated();
        jdbc = JdbcClient.create(TestDatabase.dataSource(postgres));
        jdbc.sql("""
                INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
                SELECT 'usr-' || lpad(i::text, 7, '0'), i % 3 = 0, (ARRAY['NONE','BRONZE','SILVER','GOLD'])[1 + i % 4], i,
                       timestamptz '2026-12-03 10:00:00.123456+00' + i * interval '1 microsecond'
                  FROM generate_series(1, :n) i""").param("n", USERS).update();
    }

    @AfterEach
    void stop() {
        postgres.stop();
    }

    @Test
    void snapshotDeleteRestoreAndTheRulesAtEachStep() throws Exception {
        String before = fingerprint();

        // Before NEW_ONLY PostgreSQL is still written: no snapshot, no delete; delete names its snapshot.
        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(run("decommission-delete")).isEqualTo(ToolkitCommand.USAGE);
        toNewOnly();
        // V15: instances may still write PostgreSQL for switch-propagation (30 s) after NEW_ONLY: no snapshot yet.
        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.REFUSED);
        propagation("0 seconds");
        assertThatThrownBy(() -> sql("TRUNCATE entitlements")).hasMessageContaining("no snapshot was taken");
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.REFUSED);           // nothing deleted

        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.OK);
        long id = jdbc.sql("SELECT max(snapshot_id) FROM old_store_snapshots").query(Long.class).single();
        Path file = Path.of(jdbc.sql("SELECT location FROM old_store_snapshots WHERE snapshot_id = :id").param("id", id)
                .query(String.class).single());
        assertThat(file).exists().hasParent(dir);
        assertThat(sha256(file)).isEqualTo(value("sha256", id));
        assertThat(value("row_count", id)).isEqualTo(String.valueOf(USERS));
        assertThat(jdbc.sql("SELECT retain_until - taken_at FROM old_store_snapshots WHERE snapshot_id = :id").param("id", id)
                .query(String.class).single()).isEqualTo("30 days");                           // fixed when taken

        // A write after the snapshot: the snapshot no longer holds the table.
        sql("INSERT INTO entitlements VALUES ('stray', true, 'NONE', 1, now())");
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.REFUSED);
        assertThatThrownBy(() -> sql("TRUNCATE entitlements")).hasMessageContaining("changed after the snapshot");   // psql too
        sql("DELETE FROM entitlements WHERE user_id = 'stray'");
        // An edit in place keeps the count (and here the highest version): only the content comparison sees it.
        sql("UPDATE entitlements SET repeat_tier = 'GOLD', first_order_eligible = NOT first_order_eligible WHERE user_id = 'usr-0000001'");
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.REFUSED);
        sql("UPDATE entitlements SET repeat_tier = 'BRONZE', first_order_eligible = false WHERE user_id = 'usr-0000001'");
        assertThat(fingerprint()).isEqualTo(before);
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + (id + 1))).isEqualTo(ToolkitCommand.REFUSED);

        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.OK);
        assertThat(count("entitlements")).isZero();
        assertThat(jdbc.sql("SELECT deleted_snapshot FROM old_store_state").query(Long.class).single()).isEqualTo(id);

        // Deleted: no strategy but NEW_ONLY, the state and the record cannot be edited, the snapshot is kept.
        assertThatThrownBy(() -> strategy("DUAL_NEW_PRIMARY")).hasMessageContaining("restore them first");
        assertThatThrownBy(() -> sql("UPDATE old_store_state SET deleted_at = NULL, deleted_snapshot = NULL"))
                .hasMessageContaining("a restore needs snapshot " + id + "'s 1000 rows back");
        assertThatThrownBy(() -> sql("UPDATE old_store_state SET behind_since = NULL")).hasMessageContaining("kept by the migration guards");
        assertThatThrownBy(() -> sql("DELETE FROM old_store_snapshots")).hasMessageContaining("is a record");
        assertThatThrownBy(() -> sql("UPDATE old_store_snapshots SET retain_until = now()")).hasMessageContaining("only change allowed");
        assertThat(run("decommission-purge", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(file).exists();

        // A changed or missing file is not trusted; a table written since the deletion is not overwritten.
        byte[] original = Files.readAllBytes(file);
        Files.write(file, new byte[] {0}, StandardOpenOption.APPEND);
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.REFUSED);
        Files.delete(file);
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.REFUSED);
        Files.write(file, original);
        sql("INSERT INTO entitlements VALUES ('stray', true, 'NONE', 1, now())");
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.REFUSED);
        sql("DELETE FROM entitlements WHERE user_id = 'stray'");

        // The way back: every row as it was, byte for byte (microseconds included).
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.OK);
        assertThat(fingerprint()).isEqualTo(before);
        // PostgreSQL holds the snapshot's state, older than ScyllaDB: reads stay at 100% until a scan proves it current.
        strategy("DUAL_NEW_PRIMARY");
        assertThatThrownBy(() -> reads(0)).hasMessageContaining("PostgreSQL missed the writes");
        scan("PASS");
        reads(0);
    }

    @Test
    void afterItsRetentionTheSnapshotIsPurgedAndThereIsNoWayBack() throws Exception {
        sql("UPDATE migration_settings SET setting_value = '1 millisecond' WHERE setting_key = 'old-store-snapshot-retention'");
        propagation("0 seconds");
        toNewOnly();
        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.OK);
        long older = jdbc.sql("SELECT max(snapshot_id) FROM old_store_snapshots").query(Long.class).single();
        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.OK);
        long id = jdbc.sql("SELECT max(snapshot_id) FROM old_store_snapshots").query(Long.class).single();
        Path file = Path.of(value("location", id));
        // Only the newest snapshot may back the deletion (the one a restore will load).
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + older)).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.OK);
        Thread.sleep(5);

        // A snapshot that backs no deletion is simply removed; the one that does ends the way back.
        assertThat(run("decommission-purge", "--decommission.snapshot-id=" + older)).isEqualTo(ToolkitCommand.OK);
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.OK);   // still possible: its snapshot is kept
        assertStillNewOnly();
        assertThat(run("decommission-snapshot")).isEqualTo(ToolkitCommand.OK);
        id = jdbc.sql("SELECT max(snapshot_id) FROM old_store_snapshots").query(Long.class).single();
        file = Path.of(value("location", id));
        assertThat(run("decommission-delete", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.OK);
        Thread.sleep(5);

        assertThat(run("decommission-purge")).isEqualTo(ToolkitCommand.USAGE);
        assertThat(run("decommission-purge", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.OK);
        assertThat(file).doesNotExist();
        assertThat(jdbc.sql("SELECT purged_at >= retain_until FROM old_store_snapshots WHERE snapshot_id = :id").param("id", id)
                .query(Boolean.class).single()).isTrue();
        assertThat(run("decommission-purge", "--decommission.snapshot-id=" + id)).isEqualTo(ToolkitCommand.REFUSED);
        assertThat(run("decommission-restore")).isEqualTo(ToolkitCommand.REFUSED);
        assertThatThrownBy(() -> strategy("DUAL_NEW_PRIMARY")).hasMessageContaining("restore them first");
    }

    @Test
    void theTableIsGuardedWhateverClientSendsTheStatement() {
        // Before the migration the table is the seed's (seed --seed.replace truncates it).
        sql("TRUNCATE entitlements");
        sql("INSERT INTO entitlements VALUES ('u1', true, 'NONE', 1, now())");
        strategy("DUAL_OLD_PRIMARY");
        assertThatThrownBy(() -> sql("TRUNCATE entitlements")).hasMessageContaining("cannot be truncated under DUAL_OLD_PRIMARY");
        assertThatThrownBy(() -> sql("INSERT INTO old_store_snapshots (taken_at, location, row_count, sha256, bytes, retain_until) "
                + "VALUES (now(), 'x', 1, repeat('a', 64), 1, now())")).hasMessageContaining("taken under NEW_ONLY only");
        assertThatThrownBy(() -> sql("TRUNCATE old_store_snapshots")).hasMessageContaining("cannot be truncated");
        assertThatThrownBy(() -> sql("DELETE FROM old_store_state")).hasMessageContaining("cannot be deleted");
    }

    /** Plan step 7 through the V14 rules: DUAL_OLD_PRIMARY, reads to 100, the flip, its window (shortened), NEW_ONLY. */
    void toNewOnly() throws InterruptedException {
        strategy("DUAL_OLD_PRIMARY");
        scan("PASS");
        reads(100);
        strategy("DUAL_NEW_PRIMARY");
        sql("UPDATE migration_settings SET setting_value = '1 millisecond' WHERE setting_key = 'flip-safety-window'");
        Thread.sleep(5);
        scan("PASS");
        strategy("NEW_ONLY");
    }

    /**
     * After a restore: the strategy is still NEW_ONLY and PostgreSQL holds the snapshot's state. Here nothing wrote
     * ScyllaDB meanwhile, so the snapshot is current: a new snapshot may be taken at once.
     */
    void assertStillNewOnly() {
        assertThat(jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'")
                .query(String.class).single()).isEqualTo("NEW_ONLY");
    }

    static String sha256(Path file) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    int run(String... commandAndArgs) {
        List<String> args = new ArrayList<>(List.of(commandAndArgs));
        args.addAll(List.of(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.cassandra.contact-points=127.0.0.1:1",
                "--decommission.snapshot-dir=" + dir,
                "--toolkit.metrics.port=-1"));
        return SpringApplication.exit(SpringApplication.run(MigrationToolkitApplication.class, args.toArray(String[]::new)));
    }

    /** Every row's content in key order: equal fingerprints mean equal tables. */
    String fingerprint() {
        return jdbc.sql("SELECT md5(string_agg(user_id || '|' || first_order_eligible || '|' || repeat_tier || '|' || version "
                + "|| '|' || extract(epoch FROM updated_at)::numeric(20,6), ',' ORDER BY user_id)) FROM entitlements").query(String.class).single();
    }

    String value(String column, long id) {
        return jdbc.sql("SELECT " + column + "::text FROM old_store_snapshots WHERE snapshot_id = :id").param("id", id)
                .query(String.class).single();
    }

    long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    void strategy(String s) {
        sql("UPDATE migration_settings SET setting_value = '" + s + "' WHERE setting_key = 'entitlement-write-strategy'");
    }

    void reads(int pct) {
        sql("UPDATE feature_flags SET rollout_pct = " + pct + " WHERE flag_key = 'new-store-reads'");
    }

    void scan(String verdict) {
        sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, keyspace, report) "
                + "VALUES (now(), now(), '" + verdict + "', 0, 0, " + (verdict.equals("PASS") ? 0 : 1) + ", 0, "
                + "(SELECT setting_value FROM migration_settings WHERE setting_key = 'parity-gate-keyspace'), 'test')");   // the gate's keyspace (V17)
    }

    void propagation(String interval) {
        sql("UPDATE migration_settings SET setting_value = '" + interval + "' WHERE setting_key = 'switch-propagation'");
    }

    void sql(String statement) {
        jdbc.sql(statement).update();
    }
}

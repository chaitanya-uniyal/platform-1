package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Flyway V12: the database refuses every unsafe cutover step, whoever sends it. The invariant is "every store that
 * serves reads is written", and raising the read percentage needs a recent parity-scan PASS.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class ReadCutoverGuardIT {

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    MigrationSteps steps;

    @BeforeEach
    void start() {
        steps = new MigrationSteps(jdbc);
        steps.reset();
        jdbc.sql("DELETE FROM parity_scan_runs").update();
    }

    @AfterEach
    void reset() {
        steps.reset();
        jdbc.sql("UPDATE migration_settings SET setting_value = '1 hour' WHERE setting_key = 'parity-gate-max-age'").update();
    }

    @Test
    void raisingTheReadPercentageNeedsARecentPassingScan() {
        steps.setStrategy(WriteStrategy.DUAL_OLD_PRIMARY);

        assertThatThrownBy(() -> steps.setReads(10, false)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("no parity-scan has finished");

        steps.recordScan("PASS", Instant.now().minus(Duration.ofHours(2)));
        assertThatThrownBy(() -> steps.setReads(10, false)).hasMessageContaining("is older than 01:00:00");

        steps.recordScan("FAIL", Instant.now());
        assertThatThrownBy(() -> steps.setReads(10, false)).hasMessageContaining("is a FAIL");

        steps.recordScan("PASS", Instant.now());
        steps.setReads(10, false);
        assertThat(steps.readPct()).isEqualTo(10);

        // Each step up needs the gate again: a FAIL after the PASS closes it.
        steps.recordScan("FAIL", Instant.now());
        assertThatThrownBy(() -> steps.setReads(50, false)).hasMessageContaining("is a FAIL");
    }

    @Test
    void theMaxAgeIsData() {
        steps.setStrategy(WriteStrategy.DUAL_OLD_PRIMARY);
        steps.recordScan("PASS", Instant.now().minus(Duration.ofHours(2)));
        jdbc.sql("UPDATE migration_settings SET setting_value = '3 hours' WHERE setting_key = 'parity-gate-max-age'").update();
        steps.setReads(1, false);
        assertThat(steps.readPct()).isEqualTo(1);

        assertThatThrownBy(() -> jdbc.sql("UPDATE migration_settings SET setting_value = '0' WHERE setting_key = 'parity-gate-max-age'")
                .update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void theRollbackNeedsNoScanAndShadowChangesNoPercentage() {
        steps.moveTo(WriteStrategy.DUAL_OLD_PRIMARY, 50, false);
        jdbc.sql("DELETE FROM parity_scan_runs").update();
        jdbc.sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, "
                + "keyspace, report) VALUES (now(), now(), 'FAIL', 1, 1, 1, 0, 'test', 'test')").update();

        steps.setReads(50, true);    // shadow on: the percentage did not rise, so the FAIL does not matter
        steps.setReads(0, false);    // the rollback: always allowed (while PostgreSQL is written)
        assertThat(steps.readPct()).isZero();
    }

    @Test
    void readsNeedAStoreThatIsWritten() {
        // Nobody writes ScyllaDB under OLD_ONLY.
        steps.recordScan("PASS", Instant.now());
        assertThatThrownBy(() -> steps.setReads(1, false)).hasMessageContaining("not written under OLD_ONLY");

        steps.moveTo(WriteStrategy.DUAL_OLD_PRIMARY, 10, false);
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.OLD_ONLY)).hasMessageContaining("set it to 0 first");
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.NEW_ONLY)).hasMessageContaining("cut reads over to 100 first");

        // Under NEW_ONLY nothing writes PostgreSQL, so no read may go back there: not by lowering, deleting or truncating.
        steps.moveTo(WriteStrategy.NEW_ONLY, 100, false);
        assertThatThrownBy(() -> steps.setReads(99, false)).hasMessageContaining("not written under NEW_ONLY");
        assertThatThrownBy(() -> steps.setReads(0, false)).hasMessageContaining("not written under NEW_ONLY");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM feature_flags WHERE flag_key = 'new-store-reads'").update())
                .hasMessageContaining("not written under NEW_ONLY");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE feature_flags").update()).hasMessageContaining("cannot be truncated");
        assertThatThrownBy(() -> jdbc.sql("UPDATE feature_flags SET flag_key = 'renamed' WHERE flag_key = 'new-store-reads'")
                .update()).hasMessageContaining("cannot be renamed");

        // The way back: first a strategy that writes PostgreSQL again, then a scan proving it caught up (V14: it
        // missed the NEW_ONLY writes; SourceFlipGuardIT), then the reads.
        steps.setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);
        assertThatThrownBy(() -> steps.setReads(0, false)).hasMessageContaining("PostgreSQL missed the writes");
        steps.setPropagation("0 seconds");   // V15's margin, shortened for the test
        steps.recordScanAtDatabaseTime("PASS", Duration.ZERO);
        steps.setReads(0, false);
        assertThat(steps.readPct()).isZero();
    }

    /**
     * Write skew. At (DUAL_NEW_PRIMARY, 100): A switches to NEW_ONLY (allowed, reads are at 100) while B lowers the
     * reads to 50 (allowed, PostgreSQL is still written), at the same time. Each check alone is right; together they
     * reach NEW_ONLY with half the reads on a store nobody writes. Each guard reads the other's row FOR SHARE, so B
     * waits for A's commit, and B's check then sees NEW_ONLY.
     */
    @Test
    void aStrategyChangeAndAPercentageChangeAtTheSameTimeCannotBothPass() throws Exception {
        steps.moveTo(WriteStrategy.DUAL_NEW_PRIMARY, 100, false);
        steps.readyForNewOnly();   // V14: the flip's safety window passed and a scan checked it
        try (Connection a = dataSource.getConnection(); Connection b = dataSource.getConnection()) {
            a.setAutoCommit(false);
            b.setAutoCommit(false);
            execute(a, "UPDATE migration_settings SET setting_value = 'NEW_ONLY' WHERE setting_key = 'entitlement-write-strategy'");

            CompletableFuture<Void> lower = CompletableFuture.runAsync(() -> {
                try {
                    execute(b, "UPDATE feature_flags SET rollout_pct = 50 WHERE flag_key = 'new-store-reads'");
                    b.commit();
                } catch (SQLException e) {
                    rollback(b);
                    throw new IllegalStateException(e.getMessage(), e);
                }
            });
            assertThatThrownBy(() -> lower.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);  // B waits
            a.commit();

            assertThatThrownBy(lower::join).hasMessageContaining("not written under NEW_ONLY");
        }
        assertThat(steps.strategy()).isEqualTo(WriteStrategy.NEW_ONLY);
        assertThat(steps.readPct()).isEqualTo(100);
        steps.setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);   // leave a state reset() can walk back from
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void rollback(Connection c) {
        try {
            c.rollback();
        } catch (SQLException ignored) {
            // the connection is closed by the test
        }
    }
}

package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Plan step 7, "flip the source of truth; reverse dual-writing continues for a safety window", as rules the database
 * enforces (Flyway V14, Initiative 2 completion audit):
 * <ul>
 *   <li>NEW_ONLY only from DUAL_NEW_PRIMARY, held for {@code flip-safety-window}, with a parity-scan PASS that started
 *       after the flip (the reverse dual writes were checked, not just done);</li>
 *   <li>after NEW_ONLY, PostgreSQL has missed writes: reads may go back to it only after a PASS that started once it
 *       was written again (before V14 the rollback went straight to stale rows);</li>
 *   <li>the switch rows cannot be deleted (a new instance would fall back to OLD_ONLY / REDIS_ONLY).</li>
 * </ul>
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class SourceFlipGuardIT {

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    MigrationSteps steps;

    @BeforeEach
    void start() {
        steps = new MigrationSteps(jdbc);
        steps.reset();
    }

    @AfterEach
    void reset() {
        steps.reset();
    }

    @Test
    void aRollbackFromNewOnlyWaitsForAScanThatStartedAfterPostgresWasWrittenAgain() {
        steps.moveTo(WriteStrategy.NEW_ONLY, 100, false);
        // From here on only ScyllaDB is written: PostgreSQL misses every write.
        steps.setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);   // written again, but still without what it missed
        steps.recordScanAtDatabaseTime("PASS", Duration.ofMinutes(5));   // started BEFORE that: proves nothing
        assertThatThrownBy(() -> steps.setReads(0, false)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("PostgreSQL missed the writes made under NEW_ONLY");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM feature_flags WHERE flag_key = 'new-store-reads'").update())
                .hasMessageContaining("PostgreSQL missed the writes made under NEW_ONLY");

        // A FAIL proves nothing either; a PASS that started after the strategy change does (reconcile ran meanwhile).
        steps.recordScanAtDatabaseTime("FAIL", Duration.ZERO);
        assertThatThrownBy(() -> steps.setReads(50, false)).hasMessageContaining("PostgreSQL missed");
        // V15: a PASS that started within switch-propagation (30 s) of the change proves nothing either: an instance
        // still on NEW_ONLY may skip PostgreSQL after the scan passed that user (drill 5 run-1).
        assertThat(steps.propagation()).isEqualTo(MigrationSteps.SHIPPED_PROPAGATION);
        steps.recordScanAtDatabaseTime("PASS", Duration.ZERO);
        assertThatThrownBy(() -> steps.setReads(50, false)).hasMessageContaining("PostgreSQL missed");
        steps.setPropagation("0 seconds");
        steps.recordScanAtDatabaseTime("PASS", Duration.ZERO);
        steps.setReads(50, false);
        // The evidence is remembered: a later FAIL must not take the rollback away while PostgreSQL is written.
        steps.recordScanAtDatabaseTime("FAIL", Duration.ZERO);
        steps.setReads(0, false);
        assertThat(steps.readPct()).isZero();
    }

    @Test
    void newOnlyComesOnlyAfterTheFlipHeldForTheSafetyWindowWithAScanDuringIt() throws InterruptedException {
        steps.moveTo(WriteStrategy.DUAL_OLD_PRIMARY, 100, false);
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.NEW_ONLY)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("flip the source of truth first");

        assertThat(window()).isEqualTo(MigrationSteps.SHIPPED_WINDOW);
        steps.setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);
        steps.recordScanAtDatabaseTime("PASS", Duration.ZERO);
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.NEW_ONLY)).hasMessageContaining("safety window");

        steps.setWindow("1 millisecond");
        Thread.sleep(20);
        steps.recordScanAtDatabaseTime("PASS", Duration.ofHours(1));     // started before the flip
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.NEW_ONLY)).hasMessageContaining("started before");
        steps.recordScanAtDatabaseTime("FAIL", Duration.ZERO);
        assertThatThrownBy(() -> steps.setStrategy(WriteStrategy.NEW_ONLY)).hasMessageContaining("is a FAIL");
        steps.recordScanAtDatabaseTime("PASS", Duration.ZERO);
        steps.setStrategy(WriteStrategy.NEW_ONLY);
        assertThat(steps.strategy()).isEqualTo(WriteStrategy.NEW_ONLY);

        assertThatThrownBy(() -> steps.setWindow("0 seconds")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void theSwitchRowsCannotBeDeletedOrTruncated() {
        for (String key : new String[] {"entitlement-write-strategy", "cache-writes"}) {
            assertThatThrownBy(() -> inRolledBackTransaction(() -> jdbc.sql("DELETE FROM migration_settings WHERE setting_key = :k")
                    .param("k", key).update())).hasMessageContaining("cannot be deleted");
        }
        assertThatThrownBy(() -> inRolledBackTransaction(() -> jdbc.sql("TRUNCATE migration_settings").update()))
                .hasMessageContaining("cannot be truncated");
        assertThatThrownBy(() -> inRolledBackTransaction(() -> jdbc.sql("UPDATE migration_settings SET setting_key = 'x' "
                + "WHERE setting_key = 'entitlement-write-strategy'").update())).hasMessageContaining("cannot be renamed");
        assertThat(steps.strategy()).isEqualTo(WriteStrategy.OLD_ONLY);
        assertThat(steps.cacheWrites()).isEqualTo("REDIS_ONLY");
    }

    /** Before V14 these statements succeeded: rolled back, so a failing run cannot damage the shared database. */
    private void inRolledBackTransaction(Runnable statement) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            statement.run();
        });
    }

    private String window() {
        return jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = 'flip-safety-window'")
                .query(String.class).single();
    }

}

package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The two guards of the open-issue sweep after Initiative 3a: Flyway V17 (gate keyspace) and V18 (DELETE). */
@SpringBootTest
@Import(TestcontainersConfig.class)
class SweepGuardsIT {

    @Autowired JdbcClient jdbc;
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
        jdbc.sql("DELETE FROM entitlements WHERE user_id LIKE 'sweep-%'").update();
    }

    /** V17: a PASS can be recorded only for the keyspace the gate is for; a FAIL of any keyspace can. */
    @Test
    void aPassOfAnotherKeyspaceCannotOpenTheGate() {
        assertThat(jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = 'parity-gate-keyspace'")
                .query(String.class).single()).isEqualTo("discount");
        assertThatThrownBy(() -> scan("PASS", "lab_copy")).hasMessageContaining("a PASS of keyspace lab_copy cannot be recorded");
        assertThatCode(() -> scan("FAIL", "lab_copy")).doesNotThrowAnyException();
        assertThatCode(() -> scan("PASS", "discount")).doesNotThrowAnyException();
        assertThatThrownBy(() -> jdbc.sql("UPDATE parity_scan_runs SET keyspace = 'lab_copy' WHERE verdict = 'PASS'").update())
                .hasMessageContaining("cannot be recorded");                       // nor relabelled afterwards
    }

    /** V18: DELETE of entitlements is refused while PostgreSQL is written under a dual strategy, allowed otherwise. */
    @Test
    void rowsCannotBeDeletedUnderADualStrategy() {
        jdbc.sql("INSERT INTO entitlements VALUES ('sweep-1', true, 'NONE', 1, now())").update();
        steps.setStrategy(WriteStrategy.DUAL_OLD_PRIMARY);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM entitlements WHERE user_id = 'sweep-1'").update())
                .hasMessageContaining("cannot be deleted under DUAL_OLD_PRIMARY");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM entitlements").update())
                .hasMessageContaining("cannot be deleted under DUAL_OLD_PRIMARY");
        steps.setStrategy(WriteStrategy.OLD_ONLY);
        assertThat(jdbc.sql("DELETE FROM entitlements WHERE user_id = 'sweep-1'").update()).isEqualTo(1);
    }

    private void scan(String verdict, String keyspace) {
        jdbc.sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, "
                        + "keyspace, report) VALUES (now(), now(), :v, 0, 0, :m, 0, :k, 'test')")
                .param("v", verdict).param("m", verdict.equals("PASS") ? 0 : 1).param("k", keyspace).update();
    }
}

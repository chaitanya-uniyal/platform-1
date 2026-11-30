package com.platform1.discount.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Flyway V11: the audit trail of configuration rows, and the freeze of a running experiment. */
@SpringBootTest
@Import(TestcontainersConfig.class)
class ConfigAuditIT {

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    List<Map<String, Object>> audit(String table, String key, String value) {
        return jdbc.sql("SELECT operation, old_row ->> 'rollout_pct' AS old_pct, new_row ->> 'rollout_pct' AS new_pct, reason, "
                        + "changed_by FROM config_audit WHERE table_name = :t AND new_row ->> :k = :v ORDER BY audit_id")
                .param("t", table).param("k", key).param("v", value).query().listOfRows();
    }

    @Test
    void everyChangeOfAFlagIsRecordedWithWhoAndWhy() {
        String flag = "audit-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO feature_flags (flag_key, rollout_pct) VALUES (:f, 0)").param("f", flag).update();
        tx.executeWithoutResult(s -> {
            jdbc.sql("SET LOCAL audit.reason = 'canary 0 -> 10, ticket 42'").update();
            jdbc.sql("UPDATE feature_flags SET rollout_pct = 10 WHERE flag_key = :f").param("f", flag).update();
        });

        List<Map<String, Object>> rows = audit("feature_flags", "flag_key", flag);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("operation", "INSERT");
        assertThat(rows.get(1)).containsEntry("operation", "UPDATE").containsEntry("old_pct", "0").containsEntry("new_pct", "10")
                .containsEntry("reason", "canary 0 -> 10, ticket 42");
        assertThat((String) rows.get(1).get("changed_by")).isNotBlank();
    }

    @Test
    void aTruncateIsRecordedToo() {
        long before = jdbc.sql("SELECT count(*) FROM config_audit WHERE table_name = 'experiments' AND operation = 'TRUNCATE'")
                .query(Long.class).single();
        jdbc.sql("TRUNCATE exposure_log, experiments").update();
        assertThat(jdbc.sql("SELECT count(*) FROM config_audit WHERE table_name = 'experiments' AND operation = 'TRUNCATE'")
                .query(Long.class).single()).isEqualTo(before + 1);
    }

    @Test
    void campaignSpendingIsNotAuditedButAPauseIs() {
        String id = "audit-c-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO campaigns VALUES (:id, 100.00, 100.00, 5.00, 'ACTIVE')").param("id", id).update();
        jdbc.sql("UPDATE campaigns SET budget_remaining = 90.00 WHERE campaign_id = :id").param("id", id).update();
        jdbc.sql("UPDATE campaigns SET status = 'PAUSED' WHERE campaign_id = :id").param("id", id).update();

        assertThat(audit("campaigns", "campaign_id", id)).extracting(r -> r.get("operation")).containsExactly("INSERT", "UPDATE");
    }

    @Test
    void aRunningExperimentIsFrozenAndAStoppedOneNeverRunsAgain() {
        String id = "audit-e-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO experiments VALUES (:id, :id, '[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50}]', 100, 'DRAFT')")
                .param("id", id).update();
        jdbc.sql("UPDATE experiments SET traffic_pct = 50 WHERE experiment_id = :id").param("id", id).update();   // DRAFT: fine
        jdbc.sql("UPDATE experiments SET status = 'RUNNING' WHERE experiment_id = :id").param("id", id).update();
        try {
            assertThatThrownBy(() -> jdbc.sql("UPDATE experiments SET traffic_pct = 80 WHERE experiment_id = :id").param("id", id).update())
                    .hasMessageContaining("is RUNNING");
            assertThatThrownBy(() -> jdbc.sql("UPDATE experiments SET variants = '[{\"name\":\"control\",\"weight\":90},{\"name\":\"t\",\"weight\":10}]' "
                    + "WHERE experiment_id = :id").param("id", id).update()).hasMessageContaining("is RUNNING");
            jdbc.sql("UPDATE experiments SET name = :n WHERE experiment_id = :id").param("n", id + "-renamed").param("id", id).update();
        } finally {
            jdbc.sql("UPDATE experiments SET status = 'STOPPED' WHERE experiment_id = :id").param("id", id).update();
        }
        assertThatThrownBy(() -> jdbc.sql("UPDATE experiments SET status = 'RUNNING' WHERE experiment_id = :id").param("id", id).update())
                .hasMessageContaining("cannot run again");
    }
}

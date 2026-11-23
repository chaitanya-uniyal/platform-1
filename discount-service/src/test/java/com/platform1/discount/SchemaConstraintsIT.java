package com.platform1.discount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.rules.JdbcRuleCatalog;
import com.platform1.discount.rules.RuleType;
import com.platform1.discount.support.TestcontainersConfig;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The constraints are our last line of defence, so we prove they actually fire. */
@SpringBootTest
@Import(TestcontainersConfig.class)
class SchemaConstraintsIT {

    @Autowired JdbcClient jdbc;
    @Autowired JdbcRuleCatalog rules;

    private String campaign() {
        String id = "c-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO campaigns VALUES (:id, 100.00, 100.00, 10.00, 'ACTIVE')").param("id", id).update();
        return id;
    }

    private void redeem(String key, String campaignId, String amount) {
        jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) VALUES (:k, 'u', :c, :a::numeric)")
                .param("k", key).param("c", campaignId).param("a", amount).update();
    }

    @Test
    void migrationsSeedTheDefaultRules() {
        assertThat(rules.allRules()).extracting("type")
                .containsExactlyInAnyOrder(RuleType.CAMPAIGN_OVERRIDE, RuleType.FIRST_ORDER, RuleType.REPEAT_TIER);
    }

    @Test
    void duplicateIdempotencyKeyIsRejected() {
        String c = campaign();
        redeem("key-1", c, "5.00");
        assertThatThrownBy(() -> redeem("key-1", c, "5.00")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void budgetCannotGoNegative() {
        String c = campaign();
        assertThatThrownBy(() -> jdbc.sql("UPDATE campaigns SET budget_remaining = -1 WHERE campaign_id = :c")
                        .param("c", c).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void nonPositiveRedemptionAmountIsRejected() {
        String c = campaign();
        assertThatThrownBy(() -> redeem("k-" + UUID.randomUUID(), c, "0.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}

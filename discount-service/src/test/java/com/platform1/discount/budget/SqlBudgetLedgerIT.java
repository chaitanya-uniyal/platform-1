package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.support.TestcontainersConfig;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfig.class)
class SqlBudgetLedgerIT {

    @Autowired SqlBudgetLedger ledger;
    @Autowired JdbcClient jdbc;
    Campaigns campaigns;

    @BeforeEach
    void setUp() {
        campaigns = new Campaigns(jdbc);
    }

    private BigDecimal userSpent(String user, String campaign) {
        return jdbc.sql("SELECT COALESCE((SELECT spent FROM user_campaign_spend WHERE user_id=:u AND campaign_id=:c), 0)")
                .param("u", user).param("c", campaign).query(BigDecimal.class).single();
    }

    @Test
    void spendsAndRecordsUserSpend() {
        String c = campaigns.create("10.00", "5.00");
        ledger.reserve(c, "u1", new BigDecimal("3.50"));
        assertThat(campaigns.remaining(c)).isEqualByComparingTo("6.50");
        assertThat(userSpent("u1", c)).isEqualByComparingTo("3.50");
    }

    @Test
    void rejectsWhenBudgetIsShortAndLeavesNoTrace() {
        String c = campaigns.create("1.00", "5.00");
        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("2.00")))
                .isInstanceOf(BudgetRejectedException.class).extracting("reason").isEqualTo(RejectionReason.INSUFFICIENT_BUDGET);
        assertThat(campaigns.remaining(c)).isEqualByComparingTo("1.00");
        assertThat(userSpent("u1", c)).isEqualByComparingTo("0");   // the cap increment was rolled back
    }

    @Test
    void enforcesPerUserCapAcrossCalls() {
        String c = campaigns.create("100.00", "3.00");
        ledger.reserve(c, "u1", new BigDecimal("2.00"));
        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("1.50")))
                .extracting("reason").isEqualTo(RejectionReason.USER_CAP_EXCEEDED);
        ledger.reserve(c, "u1", new BigDecimal("1.00"));             // exactly reaching the cap is allowed
        assertThat(userSpent("u1", c)).isEqualByComparingTo("3.00");
        assertThatThrownBy(() -> ledger.reserve(c, "u2", new BigDecimal("3.01")))
                .extracting("reason").isEqualTo(RejectionReason.USER_CAP_EXCEEDED); // first-insert path
    }

    @Test
    void rejectsUnknownAndInactiveCampaigns() {
        assertThatThrownBy(() -> ledger.reserve("nope", "u1", BigDecimal.ONE))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_FOUND);
        String c = campaigns.create("10.00", "5.00");
        campaigns.setStatus(c, "PAUSED");
        assertThatThrownBy(() -> ledger.reserve(c, "u1", BigDecimal.ONE))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Test
    void rejectsInvalidAmounts() {
        String c = campaigns.create("10.00", "5.00");
        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("0.00"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("-1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("0.001"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void manyUsersRacingForTheLastUnitsNeverOverspend() throws Exception {
        String c = campaigns.create("10.00", "100.00");
        RaceHarness.Outcome o = RaceHarness.race(ledger, c, i -> "racer-" + i, new BigDecimal("1.00"), 100, 32);
        assertThat(o.accepted()).isEqualTo(10);
        assertThat(o.rejected()).isEqualTo(90);
        assertThat(o.errors()).isZero();
        assertThat(campaigns.remaining(c)).isEqualByComparingTo("0.00");
    }

    @Test
    void oneUserRacingAgainstTheirOwnCapNeverExceedsIt() throws Exception {
        String c = campaigns.create("100.00", "3.00");
        RaceHarness.Outcome o = RaceHarness.race(ledger, c, i -> "greedy", new BigDecimal("1.00"), 40, 16);
        assertThat(o.accepted()).isEqualTo(3);
        assertThat(o.errors()).isZero();
        assertThat(userSpent("greedy", c)).isEqualByComparingTo("3.00");
        assertThat(campaigns.remaining(c)).isEqualByComparingTo("97.00");
    }
}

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

/**
 * The guarantees EVERY budget ledger must give (contract test). Subclasses: SqlBudgetLedgerIT (Option A),
 * RedisBudgetLedgerIT (Option B). Same scenarios, same expected numbers.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
abstract class BudgetLedgerContract {

    @Autowired JdbcClient jdbc;
    Campaigns campaigns;

    abstract BudgetLedger ledger();

    /** How much this ledger believes the user has spent in the campaign. */
    abstract BigDecimal spentBy(String user, String campaign);

    @BeforeEach
    void setUpCampaigns() {
        campaigns = new Campaigns(jdbc);
    }

    @Test
    void spendsAndRecordsUserSpend() {
        String c = campaigns.create("10.00", "5.00");
        ledger().reserve(c, "u1", new BigDecimal("3.50"));
        assertThat(ledger().remaining(c)).isEqualByComparingTo("6.50");
        assertThat(spentBy("u1", c)).isEqualByComparingTo("3.50");
    }

    @Test
    void rejectsWhenBudgetIsShortAndLeavesNoTrace() {
        String c = campaigns.create("1.00", "5.00");
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("2.00")))
                .isInstanceOf(BudgetRejectedException.class).extracting("reason").isEqualTo(RejectionReason.INSUFFICIENT_BUDGET);
        assertThat(ledger().remaining(c)).isEqualByComparingTo("1.00");
        assertThat(spentBy("u1", c)).isEqualByComparingTo("0");
    }

    @Test
    void enforcesPerUserCapAcrossCalls() {
        String c = campaigns.create("100.00", "3.00");
        ledger().reserve(c, "u1", new BigDecimal("2.00"));
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("1.50")))
                .extracting("reason").isEqualTo(RejectionReason.USER_CAP_EXCEEDED);
        ledger().reserve(c, "u1", new BigDecimal("1.00"));            // exactly reaching the cap is allowed
        assertThat(spentBy("u1", c)).isEqualByComparingTo("3.00");
        assertThatThrownBy(() -> ledger().reserve(c, "u2", new BigDecimal("3.01")))
                .extracting("reason").isEqualTo(RejectionReason.USER_CAP_EXCEEDED); // first spend of a user
    }

    @Test
    void rejectsUnknownAndInactiveCampaigns() {
        assertThatThrownBy(() -> ledger().reserve("nope-" + System.nanoTime(), "u1", BigDecimal.ONE))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_FOUND);
        String c = campaigns.create("10.00", "5.00");
        campaigns.setStatus(c, "PAUSED");
        assertThatThrownBy(() -> ledger().reserve(c, "u1", BigDecimal.ONE))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Test
    void rejectsInvalidAmounts() {
        String c = campaigns.create("10.00", "5.00");
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("0.00"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("-1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("0.001"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void releaseGivesBackBudgetAndUserSpend() {
        String c = campaigns.create("10.00", "5.00");
        long token = ledger().reserve(c, "u1", new BigDecimal("4.00"));
        ledger().release(c, "u1", new BigDecimal("4.00"), token);
        assertThat(ledger().remaining(c)).isEqualByComparingTo("10.00");
        assertThat(spentBy("u1", c)).isEqualByComparingTo("0");
    }

    @Test
    void manyUsersRacingForTheLastUnitsNeverOverspend() throws Exception {
        String c = campaigns.create("10.00", "100.00");
        RaceHarness.Outcome o = RaceHarness.race(ledger(), c, i -> "racer-" + i, new BigDecimal("1.00"), 100, 32);
        assertThat(o.accepted()).isEqualTo(10);
        assertThat(o.rejected()).isEqualTo(90);
        assertThat(o.errors()).isZero();
        assertThat(ledger().remaining(c)).isEqualByComparingTo("0.00");
    }

    @Test
    void oneUserRacingAgainstTheirOwnCapNeverExceedsIt() throws Exception {
        String c = campaigns.create("100.00", "3.00");
        RaceHarness.Outcome o = RaceHarness.race(ledger(), c, i -> "greedy", new BigDecimal("1.00"), 40, 16);
        assertThat(o.accepted()).isEqualTo(3);
        assertThat(o.errors()).isZero();
        assertThat(spentBy("greedy", c)).isEqualByComparingTo("3.00");
        assertThat(ledger().remaining(c)).isEqualByComparingTo("97.00");
    }
}

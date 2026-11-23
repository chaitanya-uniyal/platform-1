package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisBudgetLedgerIT extends BudgetLedgerContract {

    @Autowired RedisBudgetLedger redisLedger;
    @Autowired StringRedisTemplate redis;

    @Override
    BudgetLedger ledger() {
        return redisLedger;
    }

    @Override
    BigDecimal spentBy(String user, String campaign) {
        String v = redis.opsForValue().get(RedisBudgetLedger.userKey(campaign, user));
        return v == null ? BigDecimal.ZERO : new BigDecimal(v).movePointLeft(2);
    }

    private void redeemDurably(String campaign, String user, String amount) {
        jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) VALUES (gen_random_uuid()::text, :u, :c, :a::numeric)")
                .param("u", user).param("c", campaign).param("a", amount).update();
    }

    @Test
    void losingRedisStateRebuildsItFromDurableRedemptions() {
        String c = campaigns.create("10.00", "5.00");
        redeemDurably(c, "u1", "4.00");                   // 4.00 already spent and recorded in PostgreSQL
        redeemDurably(c, "u2", "1.00");

        ledger().reserve(c, "u1", new BigDecimal("1.00"));  // first use loads: remaining 5.00 → 4.00, u1 4.00 → 5.00
        assertThat(ledger().remaining(c)).isEqualByComparingTo("4.00");
        assertThatThrownBy(() -> ledger().reserve(c, "u1", new BigDecimal("0.01")))
                .extracting("reason").isEqualTo(RejectionReason.USER_CAP_EXCEEDED); // u1's history survived the load

        redisLedger.invalidate(c);                         // simulate losing Redis state
        assertThat(redis.hasKey(RedisBudgetLedger.campaignKey(c))).isFalse();
        // The 1.00 reserved above was never recorded as a redemption, so after the rebuild it is back in the budget:
        // a leak in the SAFE direction (under-spend), never overspend.
        ledger().reserve(c, "u2", new BigDecimal("1.00"));
        assertThat(ledger().remaining(c)).isEqualByComparingTo("4.00");
    }

    @Test
    void pausedCampaignStopsSpendingOnlyAfterInvalidate() {
        String c = campaigns.create("10.00", "5.00");
        ledger().reserve(c, "u1", new BigDecimal("1.00"));
        campaigns.setStatus(c, "PAUSED");
        // Documented sharp edge: Redis does not see the PostgreSQL status change by itself.
        ledger().reserve(c, "u2", new BigDecimal("1.00"));
        redisLedger.invalidate(c);
        assertThatThrownBy(() -> ledger().reserve(c, "u3", new BigDecimal("1.00")))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Test
    void concurrentFirstUseLoadsTheCampaignOnce() throws Exception {
        String c = campaigns.create("50.00", "100.00");
        // 200 cold requests race to load and spend; a double load would reset "remaining" and allow overspend.
        RaceHarness.Outcome o = RaceHarness.race(ledger(), c, i -> "cold-" + i, new BigDecimal("1.00"), 200, 32);
        assertThat(o.accepted()).isEqualTo(50);
        assertThat(o.errors()).isZero();
        assertThat(ledger().remaining(c)).isEqualByComparingTo("0.00");
    }

    /** Review finding: a release() for a reservation made before a reload must not credit budget the reload never debited. */
    @Test
    void releaseOfAPreReloadReservationDoesNotInventBudget() {
        String c = campaigns.create("10.00", "10.00");
        long token = ledger().reserve(c, "u1", new BigDecimal("4.00")); // in Redis only, never recorded
        redisLedger.invalidate(c);
        ledger().reserve(c, "u2", new BigDecimal("1.00"));      // reload from PostgreSQL: 10.00 → 9.00
        ledger().release(c, "u1", new BigDecimal("4.00"), token); // late compensation for the forgotten reservation
        assertThat(ledger().remaining(c)).isEqualByComparingTo("9.00");
    }

    /** Review finding: a loader that read PostgreSQL before a pause/edit must not re-install the old ACTIVE state. */
    @Test
    void loaderThatReadBeforeAnInvalidateCannotInstallStaleState() {
        String c = campaigns.create("10.00", "5.00");
        long genSeenByLoader = redisLedger.currentGen(c);       // loader reads the generation, then PostgreSQL...
        redisLedger.invalidate(c);                              // ...meanwhile the campaign is paused or edited
        boolean installed = redisLedger.tryLoad(c, genSeenByLoader, 1000, 500, List.of(), List.of());
        assertThat(installed).isFalse();
        assertThat(redis.hasKey(RedisBudgetLedger.campaignKey(c))).isFalse();
    }
}

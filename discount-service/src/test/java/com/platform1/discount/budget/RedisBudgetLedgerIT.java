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

        redisLedger.invalidate(c);                         // the campaign's state is dropped (pause, edit, eviction)
        assertThat(redis.hasKey(RedisBudgetLedger.campaignKey(c))).isFalse();
        // The 1.00 reserved above is not a redemption (yet), but it is still in flight: its transaction may commit
        // later, so the rebuild subtracts it (5.00 - 1.00), then u2 spends 1.00.
        ledger().reserve(c, "u2", new BigDecimal("1.00"));
        assertThat(ledger().remaining(c)).isEqualByComparingTo("3.00");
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
        long token = ledger().reserve(c, "u1", new BigDecimal("4.00"), "pre-reload"); // in flight, never recorded
        redisLedger.invalidate(c);
        ledger().reserve(c, "u2", new BigDecimal("1.00"));      // reload: 10.00 - 4.00 in flight = 6.00 → 5.00
        ledger().release(c, "u1", new BigDecimal("4.00"), token, "pre-reload"); // late compensation, older epoch
        assertThat(ledger().remaining(c)).isEqualByComparingTo("5.00");        // no credit: an under-spend, never more
        assertThat(redisLedger.liveInflight(c)).doesNotContainKey("pre-reload");  // but no longer in flight
    }

    /**
     * The overspend window this closes (I1 Phase 5 open issue): a reservation whose transaction has not committed yet,
     * then a reload (pause/edit, eviction), then the commit. Before, the reload forgot the 6.00 and allowed 10.00 more.
     */
    @Test
    void aReservationThatCommitsAfterAReloadIsCountedExactlyOnce() {
        String c = campaigns.create("10.00", "10.00");
        ledger().reserve(c, "u1", new BigDecimal("6.00"), "k-inflight");   // the redemption's transaction is still open
        redisLedger.invalidate(c);
        ledger().prepare(c);                                                // reload while it is in flight
        assertThat(ledger().remaining(c)).isEqualByComparingTo("4.00");     // before the fix: 10.00

        jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) VALUES ('k-inflight', 'u1', :c, 6.00)")
                .param("c", c).update();                                    // ...and now it commits
        assertThatThrownBy(() -> ledger().reserve(c, "u2", new BigDecimal("5.00")))
                .extracting("reason").isEqualTo(RejectionReason.INSUFFICIENT_BUDGET);   // before: accepted, 11.00 of 10.00

        redisLedger.invalidate(c);
        ledger().prepare(c);                                                // committed: in the SUM, not subtracted again
        assertThat(ledger().remaining(c)).isEqualByComparingTo("4.00");
        assertThat(spentBy("u1", c)).isEqualByComparingTo("6.00");
    }

    @Test
    void anExpiredInFlightEntryIsDroppedAtTheNextReload() {
        String c = campaigns.create("10.00", "10.00");
        ledger().prepare(c);
        // A reservation whose process died long ago: its entry expired (score in the past).
        redis.opsForZSet().add(RedisBudgetLedger.inflightKey(c), "crashed", 1);
        redis.opsForHash().put(RedisBudgetLedger.inflightDetailsKey(c), "crashed", "u9\n300");
        redisLedger.invalidate(c);
        ledger().prepare(c);

        assertThat(ledger().remaining(c)).isEqualByComparingTo("10.00");
        assertThat(redis.opsForZSet().size(RedisBudgetLedger.inflightKey(c))).isZero();
        assertThat(redis.opsForHash().hasKey(RedisBudgetLedger.inflightDetailsKey(c), "crashed")).isFalse();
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

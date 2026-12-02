package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The open-issue sweep's budget fixes against real PostgreSQL and Redis (SYNTHETIC campaigns): the Redis guard
 * (eviction policy, restart detection, following campaign edits), the batched load of a large campaign, and the
 * reconciler for both ledgers. The guard is built by hand: as a bean it exists only with budget.ledger=redis.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class BudgetSafetyIT {

    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired RedisBudgetLedger ledger;
    @Autowired BudgetReconciler reconciler;
    Campaigns campaigns;
    RedisBudgetGuard guard;

    @BeforeEach
    void setUp() {
        campaigns = new Campaigns(jdbc);
        guard = new RedisBudgetGuard(redis, jdbc, ledger, new SimpleMeterRegistry());
        guard.check();                                       // first round: records run_id and the audit position
    }

    void config(String policy) {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().setConfig("maxmemory-policy", policy);
            return null;
        });
    }

    /** CONFIG SET maxmemory-policy exists only on Redis; on Dragonfly see DragonflyBudgetLedgerIT (cache mode). */
    @Test
    void anEvictingRedisRefusesSpendsUntilThePolicyIsNoeviction() {
        assumeTrue(redis.execute((RedisCallback<Properties>) c -> c.serverCommands().info("server"))
                .getProperty("dragonfly_version") == null, "Redis only");
        String c = campaigns.create("10.00", "10.00");
        try {
            config("allkeys-lru");
            guard.check();
            assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("1.00")))
                    .extracting("reason").isEqualTo(RejectionReason.LEDGER_UNAVAILABLE);
        } finally {
            config("noeviction");
            guard.check();
        }
        ledger.reserve(c, "u1", new BigDecimal("1.00"));
        assertThat(ledger.remaining(c)).isEqualByComparingTo("9.00");
    }

    @Test
    void aRedisRestartInvalidatesEveryCampaign() {
        String c = campaigns.create("10.00", "10.00");
        ledger.reserve(c, "u1", new BigDecimal("1.00"));
        assertThat(ledger.isLoaded(c)).isTrue();
        redis.opsForValue().set(RedisBudgetGuard.RUN_ID_KEY, "a-run-before-the-restart");   // as after an AOF restore

        guard.check();

        assertThat(ledger.isLoaded(c)).isFalse();             // reloads from PostgreSQL on the next spend
        assertThat(redis.opsForValue().get(RedisBudgetGuard.RUN_ID_KEY)).isNotEqualTo("a-run-before-the-restart");
    }

    @Test
    void aPauseByPlainSqlStopsSpendingWithinOneCheck() {
        String c = campaigns.create("10.00", "10.00");
        ledger.reserve(c, "u1", new BigDecimal("1.00"));
        campaigns.setStatus(c, "PAUSED");                     // no admin API: a plain UPDATE, recorded by V11's trigger

        guard.check();

        assertThatThrownBy(() -> ledger.reserve(c, "u2", new BigDecimal("1.00")))
                .extracting("reason").isEqualTo(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Test
    void aTruncateOfCampaignsInvalidatesEveryLoadedCampaign() {
        String c = campaigns.create("10.00", "10.00");
        ledger.reserve(c, "u1", new BigDecimal("1.00"));
        // What the V11 statement trigger records for TRUNCATE campaigns (written directly: truncating the shared table
        // would break the other tests' campaigns).
        jdbc.sql("INSERT INTO config_audit (table_name, operation) VALUES ('campaigns', 'TRUNCATE')").update();

        guard.check();

        assertThat(ledger.isLoaded(c)).isFalse();
    }

    @Test
    void theGuardRunsOnItsOwnScheduleAndStops() throws Exception {
        RedisBudgetGuard scheduled = new RedisBudgetGuard(redis, jdbc, ledger, new SimpleMeterRegistry());
        scheduled.start();                                   // runs a first check at once, then every second
        try {
            assertThat(scheduled.isRunning()).isTrue();
            String c = campaigns.create("10.00", "10.00");
            ledger.reserve(c, "u1", new BigDecimal("1.00"));
            campaigns.setStatus(c, "PAUSED");
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
            while (ledger.isLoaded(c) && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertThat(ledger.isLoaded(c)).isFalse();         // the scheduled check followed the pause
        } finally {
            scheduled.stop();
        }
        assertThat(scheduled.isRunning()).isFalse();
    }

    @Test
    void aLargeCampaignIsLoadedInBatches() {
        String c = campaigns.create("100000.00", "50.00");
        int users = RedisBudgetLedger.USER_BATCH * 2 + 500;   // three batches
        jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) "
                        + "SELECT gen_random_uuid()::text, 'big-' || g, :c, 0.25 + (g % 4) FROM generate_series(1, :n) g")
                .param("c", c).param("n", users).update();

        ledger.prepare(c);

        BigDecimal spent = jdbc.sql("SELECT SUM(amount) FROM redemptions WHERE campaign_id = :c").param("c", c)
                .query(BigDecimal.class).single();
        assertThat(ledger.remaining(c)).isEqualByComparingTo(new BigDecimal("100000.00").subtract(spent));
        for (int g : new int[] {1, RedisBudgetLedger.USER_BATCH, RedisBudgetLedger.USER_BATCH + 1, users}) {
            String v = redis.opsForValue().get(RedisBudgetLedger.userKey(c, "big-" + g));
            assertThat(new BigDecimal(v).movePointLeft(2)).as("user big-" + g)
                    .isEqualByComparingTo(new BigDecimal("0.25").add(BigDecimal.valueOf(g % 4)));
        }
    }

    @Test
    void theReconcilerFindsSqlDriftExactly() {
        String ok = campaigns.create("10.00", "10.00");
        String drift = campaigns.create("10.00", "10.00");
        jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) VALUES (gen_random_uuid()::text, 'u1', :c, 3.00)")
                .param("c", drift).update();                     // a redemption the SQL ledger never spent

        assertThat(reconciler.reconcileOnce("sql")).contains(drift).doesNotContain(ok);

        jdbc.sql("UPDATE campaigns SET budget_remaining = 7.00 WHERE campaign_id = :c").param("c", drift).update();
        jdbc.sql("INSERT INTO user_campaign_spend (user_id, campaign_id, spent) VALUES ('u1', :c, 3.00)").param("c", drift).update();
        assertThat(reconciler.reconcileOnce("sql")).doesNotContain(drift);
    }

    @Test
    void theReconcilerFindsRedisBudgetThatCouldBeSpentTwice() {
        String c = campaigns.create("10.00", "10.00");
        ledger.reserve(c, "u1", new BigDecimal("2.00"));         // in flight, not committed: Redis LOWER than PostgreSQL
        assertThat(reconciler.reconcileOnce("redis")).doesNotContain(c);

        redis.opsForHash().put(RedisBudgetLedger.campaignKey(c), "remaining", "1500");   // 15.00 > 10.00 durable
        assertThat(reconciler.reconcileOnce("redis")).contains(c);
    }
}

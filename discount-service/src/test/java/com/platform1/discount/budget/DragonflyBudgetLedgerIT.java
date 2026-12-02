package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.GenericContainer;

/**
 * I2 Phase 7: the Redis budget ledger's whole contract, and its guard, against Dragonfly v2.1.0 instead of Redis. Its own
 * containers (not the suite's Redis), so CI checks Dragonfly compatibility on every build. The Lua scripts, hash tags,
 * TIME inside a script and SCAN run unchanged; the guard needed two changes (eviction policy from INFO memory, and a
 * start-time identity because Dragonfly has no run_id): see RedisBudgetGuard.
 */
class DragonflyBudgetLedgerIT extends BudgetLedgerContract {

    static final GenericContainer<?> store = dragonfly();
    static final GenericContainer<?> cache = dragonfly("--cache_mode=true");
    static final List<LettuceConnectionFactory> factories = new ArrayList<>();

    @Autowired PlatformTransactionManager tx;
    @Autowired BudgetProperties props;
    StringRedisTemplate df;
    RedisBudgetLedger dfLedger;

    static GenericContainer<?> dragonfly(String... extra) {
        List<String> args = new ArrayList<>(List.of("--version_check=false", "--proactor_threads=2", "--maxmemory=512mb",
                "--dbfilename="));
        args.addAll(List.of(extra));
        GenericContainer<?> c = new GenericContainer<>(TestcontainersConfig.DRAGONFLY_IMAGE).withExposedPorts(6379)
                .withCommand(args.toArray(String[]::new));
        c.start();
        return c;
    }

    static StringRedisTemplate template(GenericContainer<?> c) {
        LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(c.getHost(), c.getMappedPort(6379)));
        f.afterPropertiesSet();
        f.start();
        factories.add(f);
        return new StringRedisTemplate(f);
    }

    @AfterAll
    static void stop() {
        factories.forEach(LettuceConnectionFactory::destroy);
        store.stop();
        cache.stop();
    }

    @BeforeEach
    void wire() {
        df = template(store);
        dfLedger = new RedisBudgetLedger(df, jdbc, tx, props);
    }

    @Override
    BudgetLedger ledger() {
        return dfLedger;
    }

    @Override
    BigDecimal spentBy(String user, String campaign) {
        String v = df.opsForValue().get(RedisBudgetLedger.userKey(campaign, user));
        return v == null ? BigDecimal.ZERO : new BigDecimal(v).movePointLeft(2);
    }

    @Test
    void theGuardSeesNoevictionAndAStableIdentityWithoutRunId() throws Exception {
        String c = campaigns.create("10.00", "10.00");
        RedisBudgetGuard guard = new RedisBudgetGuard(df, jdbc, dfLedger, new SimpleMeterRegistry());
        guard.check();                                        // first sight of this server: records its identity
        dfLedger.reserve(c, "u1", new BigDecimal("1.00"));
        String identity = df.opsForValue().get(RedisBudgetGuard.RUN_ID_KEY);
        assertThat(identity).startsWith(RedisBudgetGuard.START_PREFIX);   // Dragonfly has no run_id

        for (int i = 0; i < 6; i++) {                          // 3 s of checks: TIME and uptime tick separately
            guard.check();
            Thread.sleep(500);
        }

        assertThat(dfLedger.isLoaded(c)).isTrue();             // no false "restart": nothing was invalidated
        assertThat(df.opsForValue().get(RedisBudgetGuard.RUN_ID_KEY)).isEqualTo(identity);
        dfLedger.reserve(c, "u1", new BigDecimal("1.00"));     // and spending is allowed (policy noeviction)
        assertThat(dfLedger.remaining(c)).isEqualByComparingTo("8.00");
    }

    @Test
    void aRestoredOrRestartedDragonflyInvalidatesEveryCampaign() {
        String c = campaigns.create("10.00", "10.00");
        RedisBudgetGuard guard = new RedisBudgetGuard(df, jdbc, dfLedger, new SimpleMeterRegistry());
        guard.check();
        dfLedger.reserve(c, "u1", new BigDecimal("1.00"));
        // A snapshot restore brings back the marker of an earlier start; a restart without one finds no marker.
        df.opsForValue().set(RedisBudgetGuard.RUN_ID_KEY, RedisBudgetGuard.START_PREFIX + "1700000000");

        guard.check();

        assertThat(dfLedger.isLoaded(c)).isFalse();
    }

    @Test
    void aDragonflyInCacheModeRefusesSpends() {
        StringRedisTemplate evicting = template(cache);
        RedisBudgetLedger ledger = new RedisBudgetLedger(evicting, jdbc, tx, props);
        String c = campaigns.create("10.00", "10.00");

        new RedisBudgetGuard(evicting, jdbc, ledger, new SimpleMeterRegistry()).check();

        assertThatThrownBy(() -> ledger.reserve(c, "u1", new BigDecimal("1.00")))
                .extracting("reason").isEqualTo(RejectionReason.LEDGER_UNAVAILABLE);
    }
}

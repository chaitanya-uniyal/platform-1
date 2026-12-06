package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.entitlement.SourceStore;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.FlagState;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

/**
 * Initiative 2, Phase 7: the cache move against real PostgreSQL, Redis and Dragonfly, through the cache as a request
 * reads it. Where a test must see WHICH tier answered, the two tiers are given different values for the same key on
 * purpose; otherwise both hold what the service wrote.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class CacheTiersIT {

    static final GenericContainer<?> dragonfly = new GenericContainer<>(TestcontainersConfig.DRAGONFLY_IMAGE)
            .withExposedPorts(6379)
            .withCommand("--version_check=false", "--proactor_threads=2", "--maxmemory=512mb", "--dbfilename=");

    static {
        dragonfly.start();
    }

    @DynamicPropertySource
    static void dragonflyTier(DynamicPropertyRegistry registry) {
        registry.add("cache.dragonfly.host", dragonfly::getHost);
        registry.add("cache.dragonfly.port", () -> dragonfly.getMappedPort(6379));
    }

    @AfterAll
    static void stop() {
        dragonfly.stop();
    }

    @Autowired CachingEntitlementReader reader;
    @Autowired CacheTiers tiers;
    @Autowired EntitlementRepository store;
    @Autowired FeatureFlags flags;
    @Autowired MeterRegistry metrics;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;

    MigrationSteps steps() {
        return new MigrationSteps(jdbc);
    }

    /** Moves the switches; the tier BOTH starts writing is really emptied first, as the 'flushed' statement says. */
    void stage(String writes, int pct) {
        String now = steps().cacheWrites();
        if (now.equals("REDIS_ONLY")) {
            flush(df());
        } else if (now.equals("DRAGONFLY_ONLY")) {
            flush(redis());
        }
        steps().moveCache(tx, writes, pct);
        tiers.invalidate();
        flags.invalidate();
    }

    static void flush(StringRedisTemplate tier) {
        tier.execute((RedisCallback<Void>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
    }

    @AfterEach
    void reset() {
        stage("REDIS_ONLY", 0);
    }

    StringRedisTemplate redis() {
        return tiers.template(CacheTier.REDIS);
    }

    StringRedisTemplate df() {
        return tiers.template(CacheTier.DRAGONFLY);
    }

    static String key(String user) {
        return EntitlementCache.key(SourceStore.POSTGRES, user);
    }

    String user(RepeatTier tier, long version) {
        String u = "ct-" + UUID.randomUUID();
        store.upsertIfNewer(new Entitlement(u, false, tier, version, Instant.now().truncatedTo(ChronoUnit.MILLIS)));
        return u;
    }

    void put(StringRedisTemplate tier, String user, RepeatTier value) throws Exception {
        tier.opsForValue().set(key(user), json.writeValueAsString(new Entitlement(user, false, value, 1, Instant.now())));
    }

    RepeatTier served(String user) {
        return reader.find(user).orElseThrow().repeatTier();
    }

    @Autowired EntitlementCache cache;

    /**
     * Sweep after I3a (row 30), on both servers: a reader that loaded v1 BEFORE a write of v2 committed tries to put v1
     * AFTER the writer's invalidation. With a plain delete it landed and served v1 until the TTL; the fence refuses it.
     */
    @Test
    void aFillOlderThanTheWritersFenceIsRefusedOnBothServers() {
        for (CacheTier tier : CacheTier.values()) {
            StringRedisTemplate t = tiers.template(tier);
            String u = "fence-" + UUID.randomUUID();
            Entitlement v1 = new Entitlement(u, true, RepeatTier.NONE, 1, Instant.now());
            Entitlement v2 = new Entitlement(u, false, RepeatTier.BRONZE, 2, Instant.now());

            assertThat(cache.put(tier, SourceStore.POSTGRES, v1)).isTrue();
            cache.fence(tier, u, 2);                                          // the writer, after its commit
            assertThat(cache.get(tier, SourceStore.POSTGRES, u)).isInstanceOf(CacheLookup.Miss.class);
            assertThat(cache.put(tier, SourceStore.POSTGRES, v1)).as(tier + ": the late older fill").isFalse();
            assertThat(cache.putAbsent(tier, SourceStore.POSTGRES, u)).as(tier + ": a late 'no row'").isFalse();
            assertThat(t.opsForValue().get(EntitlementCache.key(SourceStore.SCYLLA, u))).isEqualTo("__fence__:2");

            assertThat(cache.put(tier, SourceStore.POSTGRES, v2)).isTrue();   // the committed version replaces it
            assertThat(cache.get(tier, SourceStore.POSTGRES, u)).isEqualTo(new CacheLookup.Hit(v2));
            assertThat(cache.put(tier, SourceStore.POSTGRES, v1)).as(tier + ": older than the cached value").isFalse();
            assertThat(cache.putAbsent(tier, SourceStore.POSTGRES, u)).isFalse();
            assertThat(t.getExpire(key(u))).isPositive();                       // still TTL-bounded
            t.delete(List.of(key(u), EntitlementCache.key(SourceStore.SCYLLA, u)));
        }
    }

    @Test
    void underRedisOnlyNothingTouchesDragonfly() {
        String u = user(RepeatTier.SILVER, 1);
        assertThat(served(u)).isEqualTo(RepeatTier.SILVER);
        assertThat(redis().hasKey(key(u))).isTrue();
        assertThat(df().hasKey(key(u))).isFalse();
    }

    @Test
    void whileBothAreWrittenEveryFillReachesBothAndEachUserReadsTheTierItsHashPicks() throws Exception {
        stage("BOTH", 50);
        List<String> users = IntStream.range(0, 100).mapToObj(i -> user(RepeatTier.SILVER, 1)).toList();
        users.forEach(this::served);
        for (String u : users) {                                // the fill went to both tiers, whichever was read
            assertThat(redis().hasKey(key(u))).as(u).isTrue();
            assertThat(df().hasKey(key(u))).as(u).isTrue();
        }

        long fromDragonfly = 0;
        for (String u : users) {                                // now the tiers disagree on purpose: the answer names its tier
            put(redis(), u, RepeatTier.BRONZE);
            put(df(), u, RepeatTier.GOLD);
            boolean routed = CacheTiers.route(u, CacheWrites.BOTH, new FlagState(50, false)) == CacheTier.DRAGONFLY;
            assertThat(served(u)).as(u).isEqualTo(routed ? RepeatTier.GOLD : RepeatTier.BRONZE);
            fromDragonfly += routed ? 1 : 0;
        }
        assertThat(fromDragonfly).isBetween(30L, 70L);
    }

    /** Dragonfly cannot replicate back to Redis; the service's own writes to both tiers are what keep the rollback warm and right. */
    @Test
    void theRollbackServesRedisWhichStayedCurrentWhileEveryoneReadDragonfly() {
        stage("BOTH", 100);
        String u = user(RepeatTier.NONE, 1);
        assertThat(served(u)).isEqualTo(RepeatTier.NONE);       // from Dragonfly; filled into both

        store.upsertIfNewer(new Entitlement(u, false, RepeatTier.GOLD, 2, Instant.now()));
        reader.invalidate(u);                                   // what the consumer does after the commit: both tiers
        assertThat(served(u)).isEqualTo(RepeatTier.GOLD);       // from Dragonfly, again filled into both
        double redisLoadsBefore = metrics.counter("entitlement.cache", "result", "miss").count();

        stage("BOTH", 0);                                       // the rollback

        assertThat(served(u)).isEqualTo(RepeatTier.GOLD);       // Redis: current, not the v1 it held before
        assertThat(metrics.counter("entitlement.cache", "result", "miss").count()).isEqualTo(redisLoadsBefore);   // and warm
    }

    @Test
    void underDragonflyOnlyRedisIsNeitherReadNorWritten() {
        stage("DRAGONFLY_ONLY", 100);
        String u = user(RepeatTier.BRONZE, 1);
        assertThat(served(u)).isEqualTo(RepeatTier.BRONZE);
        assertThat(df().hasKey(key(u))).isTrue();
        assertThat(redis().hasKey(key(u))).isFalse();
    }

    @Test
    void aDragonflyThatDoesNotAnswerNeverFailsAReadServedByRedis() {
        stage("BOTH", 0);
        String u = user(RepeatTier.SILVER, 1);
        double before = metrics.counter("entitlement.cache.tier.errors", "tier", "dragonfly", "op", "put").count();
        dragonfly.getDockerClient().pauseContainerCmd(dragonfly.getContainerId()).exec();
        try {
            assertThat(served(u)).isEqualTo(RepeatTier.SILVER);   // Redis answered; Dragonfly's fill timed out (100 ms)
        } finally {
            dragonfly.getDockerClient().unpauseContainerCmd(dragonfly.getContainerId()).exec();
        }
        assertThat(metrics.counter("entitlement.cache.tier.errors", "tier", "dragonfly", "op", "put").count())
                .isEqualTo(before + 1);
    }

    @Test
    void enteringBothNeedsAStatementThatTheEnteredTierIsFresh() {
        assertThatThrownBy(() -> steps().setCacheWrites("BOTH")).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("missed every eviction");
        steps().enterBoth(tx, "replica");                      // e.g. Dragonfly replicated Redis until now
        assertThat(steps().cacheWrites()).isEqualTo("BOTH");
        steps().setCacheWrites("BOTH");                       // already BOTH: nothing is entered, nothing to state
    }

    /**
     * Why the statement matters: after DRAGONFLY_ONLY, Redis missed every eviction. A false 'flushed' lets an old entry
     * be served once reads go back to Redis. The database cannot check the tier; the statement is the operator's
     * promise, and it is audited with the change (config_audit, V11).
     */
    @Test
    void aFalseFreshnessStatementServesAnOldEntryWhichIsWhyTheDatabaseAsksForIt() {
        stage("BOTH", 100);
        String u = user(RepeatTier.NONE, 1);
        assertThat(served(u)).isEqualTo(RepeatTier.NONE);      // filled into both tiers
        stage("DRAGONFLY_ONLY", 100);
        store.upsertIfNewer(new Entitlement(u, false, RepeatTier.GOLD, 2, Instant.now()));
        reader.invalidate(u);                                   // evicts Dragonfly only: Redis keeps v1

        steps().enterBoth(tx, "flushed");                      // FALSE: Redis was not flushed
        steps().setCacheReads(0);
        tiers.invalidate();
        flags.invalidate();

        assertThat(served(u)).isEqualTo(RepeatTier.NONE);      // the old entitlement, from Redis
    }

    @Test
    void theDatabaseRefusesReadingATierThatIsNotWritten() {
        MigrationSteps steps = steps();
        assertThatThrownBy(() -> steps.setCacheReads(10)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("Dragonfly is not written under REDIS_ONLY");
        assertThatThrownBy(() -> steps.setCacheWrites("DRAGONFLY_ONLY")).hasMessageContaining("move reads to 100 first");

        steps.enterBoth(tx, "replica");
        steps.setCacheReads(50);
        assertThatThrownBy(() -> steps.setCacheWrites("REDIS_ONLY")).hasMessageContaining("set it to 0 first");

        steps.setCacheReads(100);
        steps.setCacheWrites("DRAGONFLY_ONLY");
        assertThatThrownBy(() -> steps.setCacheReads(99)).hasMessageContaining("Redis is not written under DRAGONFLY_ONLY");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM feature_flags WHERE flag_key = 'cache-dragonfly-reads'").update())
                .hasMessageContaining("Redis is not written");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE feature_flags").update()).hasMessageContaining("cannot be truncated");
        assertThatThrownBy(() -> jdbc.sql("UPDATE migration_settings SET setting_value = 'SOMEWHERE' WHERE setting_key = 'cache-writes'")
                .update()).isInstanceOf(DataIntegrityViolationException.class);
    }
}

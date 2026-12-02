package com.platform1.discount.cache;

import com.github.benmanes.caffeine.cache.Ticker;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.FlagState;
import com.platform1.discount.rollout.RolloutProperties;
import com.platform1.discount.rollout.SettingSwitch;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The entitlement cache's two tiers during the move from Redis to Dragonfly (Initiative 2, Phase 7), switched by two
 * rows, the same way the datastore move is:
 * <ul>
 *   <li><b>Writes</b>: {@code cache-writes} in {@code migration_settings} ({@link CacheWrites}): every fill and every
 *       eviction goes to each written tier, so both stay correct. Dragonfly cannot replicate back to Redis (measured:
 *       Redis's PSYNC and SYNC are unknown commands to it), so this is what keeps Redis a warm, correct fallback.</li>
 *   <li><b>Reads</b>: feature flag {@code cache-dragonfly-reads}: a user reads Dragonfly if their hash bucket is below
 *       {@code rollout_pct}, the same sticky buckets as every rollout; rollback is 0. The writes win over the flag:
 *       only a written tier is read.</li>
 * </ul>
 * Flyway V13 refuses the unsafe combinations in the database (a tier read but not written). Without
 * {@code cache.dragonfly.host} there is one tier: everything stays on Redis whatever the rows say. The Redis budget
 * ledger (optional) is not part of this: its keys are state, not cache, and live on the Spring Boot Redis connection.
 */
@Component
public class CacheTiers implements DisposableBean {

    static final String KEY = "cache-writes";
    private static final Logger log = LoggerFactory.getLogger(CacheTiers.class);

    private final Map<CacheTier, StringRedisTemplate> templates = new EnumMap<>(CacheTier.class);
    private final LettuceConnectionFactory dragonfly;
    private final SettingSwitch<CacheWrites> writes;
    private final FeatureFlags flags;
    private volatile boolean warnedMissing;

    public CacheTiers(StringRedisTemplate redis, DragonflyProperties props, ObjectProvider<ClientResources> resources,
                      JdbcClient jdbc, FeatureFlags flags, RolloutProperties rollout, MeterRegistry metrics) {
        this.flags = flags;
        templates.put(CacheTier.REDIS, redis);
        this.dragonfly = props.enabled() ? connect(props, resources.getIfAvailable()) : null;
        if (dragonfly != null) {
            templates.put(CacheTier.DRAGONFLY, new StringRedisTemplate(dragonfly));
        }
        this.writes = new SettingSwitch<>(KEY, CacheWrites.class, CacheWrites.REDIS_ONLY, jdbc, rollout.flagRefreshAfter(),
                metrics, "entitlement.cache.writes", "writes", (before, now) -> { }, Ticker.systemTicker(), null);
    }

    private static LettuceConnectionFactory connect(DragonflyProperties props, ClientResources resources) {
        LettuceClientConfiguration.LettuceClientConfigurationBuilder config = LettuceClientConfiguration.builder()
                .commandTimeout(props.timeout())
                .clientOptions(ClientOptions.builder()
                        .socketOptions(SocketOptions.builder().connectTimeout(props.connectTimeout()).build()).build());
        if (resources != null) {
            config.clientResources(resources);   // Spring Boot's: the same command-latency metrics as Redis
        }
        LettuceConnectionFactory f = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(props.host(), props.port()), config.build());
        f.afterPropertiesSet();
        f.start();
        return f;
    }

    /** The tiers that receive fills and evictions now (the first is not special). */
    public CacheWrites writes() {
        CacheWrites w = writes.current();
        if (dragonfly == null && w != CacheWrites.REDIS_ONLY) {
            if (!warnedMissing) {
                warnedMissing = true;
                log.warn("{} is {} but cache.dragonfly.host is not set: staying on Redis", KEY, w);
            }
            return CacheWrites.REDIS_ONLY;
        }
        return w;
    }

    /** The tier this user reads now. */
    public CacheTier readTier(String userId) {
        return route(userId, writes(), flags.state(Flag.CACHE_DRAGONFLY_READS));
    }

    /** Only a written tier is read; between two written tiers, the user's hash bucket decides. */
    public static CacheTier route(String userId, CacheWrites writes, FlagState flag) {
        if (!writes.writes(CacheTier.DRAGONFLY)) {
            return CacheTier.REDIS;
        }
        if (!writes.writes(CacheTier.REDIS)) {
            return CacheTier.DRAGONFLY;
        }
        return flag.includes(userId, Flag.CACHE_DRAGONFLY_READS) ? CacheTier.DRAGONFLY : CacheTier.REDIS;
    }

    public StringRedisTemplate template(CacheTier tier) {
        StringRedisTemplate t = templates.get(tier);
        if (t == null) {
            throw new IllegalStateException("cache tier " + tier + " is not configured");
        }
        return t;
    }

    /** For tests and operators on this instance; others follow within rollout.flag-refresh-after. */
    public void invalidate() {
        writes.invalidate();
    }

    @Override
    public void destroy() {
        if (dragonfly != null) {
            dragonfly.destroy();   // closes its connections; the shared ClientResources belong to Spring Boot
        }
    }
}

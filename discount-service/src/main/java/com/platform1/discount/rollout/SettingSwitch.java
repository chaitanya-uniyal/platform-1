package com.platform1.discount.rollout;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One enum-valued row of {@code migration_settings} (a switch changed by SQL, guarded and audited in the database),
 * read with a short JVM cache, the same rules as the feature flags: after {@code refreshAfter} the next read answers
 * from the old value and reloads in the background, so a caller never waits for the database.
 *
 * <p>A failed load NEVER changes the value: it keeps the last one that loaded (a database blip must not move traffic).
 * Until the first successful load the fallback applies: the state before the migration. {@code <gauge>{<tag>=<value>}}
 * is 1 for the value this instance applies now; the gauge reads through {@link #current()}, so every scrape also
 * triggers the refresh and an idle instance follows the row too. {@code <gauge>.load.failures} counts failed reads.
 * Used by the write strategy (I2 Phase 4) and the cache tiers (I2 Phase 7).
 */
public final class SettingSwitch<E extends Enum<E>> {

    private static final Logger log = LoggerFactory.getLogger(SettingSwitch.class);

    private final String key;
    private final Class<E> type;
    private final E fallback;
    private final JdbcClient jdbc;
    private final BiConsumer<E, E> onChange;
    private final LoadingCache<String, E> cache;
    private final Counter loadFailures;
    private volatile E lastLoaded;

    /**
     * @param gauge    metric name; {@code tag} names the value's tag on it
     * @param onChange called with (previous, new) when a load finds a different value (previous is null at first)
     * @param executor the background reload's executor; null = Caffeine's default (tests pass a direct one)
     */
    public SettingSwitch(String key, Class<E> type, E fallback, JdbcClient jdbc, Duration refreshAfter, MeterRegistry metrics,
                         String gauge, String tag, BiConsumer<E, E> onChange, Ticker ticker, Executor executor) {
        this.key = key;
        this.type = type;
        this.fallback = fallback;
        this.jdbc = jdbc;
        this.onChange = onChange;
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(refreshAfter).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(k -> load());
        this.loadFailures = Counter.builder(gauge + ".load.failures")
                .description("Failed reads of " + key + " (the last loaded value stays in force)").register(metrics);
        for (E value : type.getEnumConstants()) {
            Gauge.builder(gauge, this, s -> s.current() == value ? 1 : 0).tag(tag, value.name())
                    .description("1 for the " + key + " value this instance applies now").register(metrics);
        }
    }

    public E current() {
        return cache.get(key);
    }

    /** For whoever changed the row on this instance (tests, an operator tool); other instances follow within the interval. */
    public void invalidate() {
        cache.invalidateAll();
    }

    private E load() {
        try {
            E loaded = Enum.valueOf(type, jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = :k")
                    .param("k", key).query(String.class).single());
            if (loaded != lastLoaded) {
                log.info("{}: {} -> {}", key, lastLoaded, loaded);
                onChange.accept(lastLoaded, loaded);
            }
            lastLoaded = loaded;
            return loaded;
        } catch (RuntimeException e) {
            loadFailures.increment();
            E keep = lastLoaded == null ? fallback : lastLoaded;
            log.warn("cannot read {} ({}); keeping {}", key, e.getMessage(), keep);
            return keep;
        }
    }
}

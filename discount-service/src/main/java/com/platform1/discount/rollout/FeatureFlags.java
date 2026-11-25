package com.platform1.discount.rollout;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Flags read with a short JVM cache ({@code rollout.flag-refresh-after}, 5 s). After the interval the next read
 * still answers immediately from the old value and reloads in the background, so a flag check never waits for the
 * database (except the very first one on an instance).
 *
 * <p>How fast a change arrives. A change is served on an instance by the first request after the background reload
 * that follows it. That reload starts on the first read at least {@code refresh-after} after the previous load, so
 * the delay is at most about refresh-after + the gap until the next request + the reload time; an idle instance
 * serves its first request after the gap with the old flags. It is NOT a hard 5 s bound.
 *
 * <p>Failures. A failed load never changes routing: it keeps the last flags that loaded (a database blip must not
 * flip traffic between code paths), even after {@link #invalidate()}. If nothing has ever loaded, each flag's
 * {@link Flag#fallback()} is cached and the load is retried at the next refresh, so a database outage costs one
 * attempt per interval, not one per request. Consequence: the kill switch needs PostgreSQL; during an outage an
 * instance keeps whatever it last loaded. Failures are counted ({@code feature.flags.load.failures}) and logged
 * once per change between healthy and failing.
 *
 * <p>Visibility: {@code feature.flags.age} (seconds since the last successful load) and, per flag, the values this
 * instance is applying now: {@code feature.flags.rollout.pct{flag}} and {@code feature.flags.shadow{flag}} (1/0).
 * Comparing them across instances shows which ones have converged after a change. Every change an instance picks up
 * is logged (old and new values).
 */
@Component
public class FeatureFlags {

    private static final Logger log = LoggerFactory.getLogger(FeatureFlags.class);
    private static final String KEY = "all";
    private static final long NEVER = Long.MIN_VALUE;

    private final FeatureFlagRepository repository;
    private final MeterRegistry metrics;
    private final Ticker ticker;
    private final LoadingCache<String, Map<String, FlagState>> cache;
    private final AtomicLong lastLoadNanos = new AtomicLong(NEVER);
    private volatile Map<String, FlagState> lastLoaded;   // null until the first successful load
    private volatile boolean failing;

    @Autowired
    public FeatureFlags(FeatureFlagRepository repository, MeterRegistry metrics, RolloutProperties props) {
        this(repository, metrics, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make refresh behaviour deterministic. */
    FeatureFlags(FeatureFlagRepository repository, MeterRegistry metrics, RolloutProperties props, Ticker ticker,
                 Executor executor) {
        this.repository = repository;
        this.metrics = metrics;
        this.ticker = ticker;
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.flagRefreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> load());
        Gauge.builder("feature.flags.age", lastLoadNanos,
                        t -> t.get() == NEVER ? Double.NaN : (ticker.read() - t.get()) / 1e9)
                .baseUnit("seconds")
                .description("Seconds since this instance last loaded the feature flags successfully")
                .register(metrics);
        for (Flag flag : Flag.values()) {
            Gauge.builder("feature.flags.rollout.pct", this, f -> f.applied(flag).rolloutPct())
                    .tag("flag", flag.key()).description("rollout_pct this instance is applying now")
                    .register(metrics);
            Gauge.builder("feature.flags.shadow", this, f -> f.applied(flag).shadow() ? 1 : 0)
                    .tag("flag", flag.key()).description("shadow this instance is applying now (1 = on)")
                    .register(metrics);
        }
    }

    public FlagState state(Flag flag) {
        return cache.get(KEY).getOrDefault(flag.key(), flag.fallback());
    }

    /** For whoever changes flags on this instance (tests, a future admin API); others converge within the interval. */
    public void invalidate() {
        cache.invalidateAll();
    }

    /** What a request would get now, without triggering a load (for the gauges). */
    private FlagState applied(Flag flag) {
        Map<String, FlagState> flags = cache.getIfPresent(KEY);
        return (flags == null ? Map.<String, FlagState>of() : flags).getOrDefault(flag.key(), flag.fallback());
    }

    /** Never throws: on failure, the last flags that loaded, or (if none ever did) the fallbacks. */
    private Map<String, FlagState> load() {
        Map<String, FlagState> loaded;
        try {
            loaded = repository.findAll();
        } catch (RuntimeException e) {
            metrics.counter("feature.flags.load.failures").increment();
            if (!failing) {
                failing = true;
                log.warn("Could not load feature flags; keeping {} until the database answers",
                        lastLoaded == null ? "the fallbacks" : "the last loaded flags", e);
            }
            return lastLoaded == null ? Map.of() : lastLoaded;
        }
        if (failing) {
            failing = false;
            log.info("Feature flags load again");
        }
        logChanges(lastLoaded, loaded);
        lastLoaded = loaded;
        lastLoadNanos.set(ticker.read());
        return loaded;
    }

    private static void logChanges(Map<String, FlagState> before, Map<String, FlagState> after) {
        for (Flag flag : Flag.values()) {
            FlagState old = before == null ? null : before.get(flag.key());
            FlagState now = after.get(flag.key());
            if (!Objects.equals(old, now)) {
                log.info("Feature flag {} changed on this instance: {} -> {}", flag.key(),
                        old == null ? (before == null ? "(not loaded)" : "(no row)") : old,
                        now == null ? "(no row, fallback " + flag.fallback() + ")" : now);
            }
        }
    }
}

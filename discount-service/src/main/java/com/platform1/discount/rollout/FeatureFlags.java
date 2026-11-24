package com.platform1.discount.rollout;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Flags read with a short JVM cache ({@code rollout.flag-refresh-after}, 5 s). After the interval the next read
 * still answers immediately from the old value and reloads in the background, so a flag check never waits for the
 * database. A failed reload keeps the last known flags (a database blip must not flip traffic between code paths),
 * and is counted as {@code feature.flags.load.failures}. If no flags were ever loaded, each flag's {@link Flag#fallback()}
 * is used.
 */
@Component
public class FeatureFlags {

    private static final Logger log = LoggerFactory.getLogger(FeatureFlags.class);
    private static final String KEY = "all";

    private final FeatureFlagRepository repository;
    private final MeterRegistry metrics;
    private final LoadingCache<String, Map<String, FlagState>> cache;

    @Autowired
    public FeatureFlags(FeatureFlagRepository repository, MeterRegistry metrics, RolloutProperties props) {
        this(repository, metrics, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make refresh behaviour deterministic. */
    FeatureFlags(FeatureFlagRepository repository, MeterRegistry metrics, RolloutProperties props, Ticker ticker,
                 Executor executor) {
        this.repository = repository;
        this.metrics = metrics;
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.flagRefreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> load());
    }

    public FlagState state(Flag flag) {
        Map<String, FlagState> flags;
        try {
            flags = cache.get(KEY);
        } catch (RuntimeException e) {
            log.warn("Could not load feature flags; using fallbacks", e);
            return flag.fallback();
        }
        return flags.getOrDefault(flag.key(), flag.fallback());
    }

    /** For whoever changes flags on this instance (tests, a future admin API); others converge within the interval. */
    public void invalidate() {
        cache.invalidateAll();
    }

    private Map<String, FlagState> load() {
        try {
            return repository.findAll();
        } catch (RuntimeException e) {
            metrics.counter("feature.flags.load.failures").increment();
            throw e;
        }
    }
}

package com.platform1.discount.dualwrite;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The current {@link WriteStrategy}, read from {@code migration_settings} with a short JVM cache (the same rules as the
 * Initiative 1 feature flags): after {@code dual-write.strategy-refresh-after} the next read answers from the old value
 * and reloads in the background, so the write path never waits for the switch.
 *
 * <p>A failed load NEVER changes the strategy: it keeps the last one that loaded (a database blip must not move writes
 * between stores). Until the first successful load the fallback is {@link WriteStrategy#OLD_ONLY}, the state before
 * the migration. {@code entitlement.write.strategy{strategy}} is 1 for the strategy this instance applies now, so a
 * dashboard shows which instances have switched. The gauge reads through {@link #current()}, so every scrape also
 * triggers the background refresh: an idle instance (no events) follows the row within the refresh interval plus a
 * scrape, instead of showing the strategy of its last event (Phase 4 open issue).
 */
@Component
public class WriteStrategySwitch {

    static final String KEY = "entitlement-write-strategy";
    private static final Logger log = LoggerFactory.getLogger(WriteStrategySwitch.class);

    private final JdbcClient jdbc;
    private final LoadingCache<String, WriteStrategy> cache;
    private final Counter loadFailures;
    private volatile WriteStrategy lastLoaded;

    @Autowired
    public WriteStrategySwitch(JdbcClient jdbc, MeterRegistry metrics, DualWriteProperties props) {
        this(jdbc, metrics, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make the refresh deterministic. */
    WriteStrategySwitch(JdbcClient jdbc, MeterRegistry metrics, DualWriteProperties props, Ticker ticker, Executor executor) {
        this.jdbc = jdbc;
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.strategyRefreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> load());
        this.loadFailures = Counter.builder("entitlement.write.strategy.load.failures")
                .description("Failed reads of the write strategy (the last loaded one stays in force)").register(metrics);
        for (WriteStrategy s : WriteStrategy.values()) {
            Gauge.builder("entitlement.write.strategy", this, w -> w.current() == s ? 1 : 0).tag("strategy", s.name())
                    .description("1 for the write strategy this instance applies now").register(metrics);
        }
    }

    public WriteStrategy current() {
        return cache.get(KEY);
    }

    /** For whoever changed the row on this instance (tests, an operator tool); other instances follow within the interval. */
    public void invalidate() {
        cache.invalidateAll();
    }

    private WriteStrategy load() {
        try {
            WriteStrategy loaded = WriteStrategy.valueOf(jdbc.sql(
                            "SELECT setting_value FROM migration_settings WHERE setting_key = :k")
                    .param("k", KEY).query(String.class).single());
            if (loaded != lastLoaded) {
                log.info("entitlement write strategy: {} -> {}", lastLoaded, loaded);
                if (loaded == WriteStrategy.NEW_ONLY) {
                    log.warn("NEW_ONLY: PostgreSQL entitlements are no longer written; reads must already come from "
                            + "ScyllaDB (read cutover, Phase 6), or they will serve stale entitlements");
                }
            }
            lastLoaded = loaded;
            return loaded;
        } catch (RuntimeException e) {
            loadFailures.increment();
            WriteStrategy keep = lastLoaded == null ? WriteStrategy.OLD_ONLY : lastLoaded;
            log.warn("cannot read the write strategy ({}); keeping {}", e.getMessage(), keep);
            return keep;
        }
    }
}

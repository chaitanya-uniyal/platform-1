package com.platform1.discount.dualwrite;

import com.github.benmanes.caffeine.cache.Ticker;
import com.platform1.discount.rollout.SettingSwitch;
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

    private final SettingSwitch<WriteStrategy> setting;

    @Autowired
    public WriteStrategySwitch(JdbcClient jdbc, MeterRegistry metrics, DualWriteProperties props) {
        this(jdbc, metrics, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make the refresh deterministic. */
    WriteStrategySwitch(JdbcClient jdbc, MeterRegistry metrics, DualWriteProperties props, Ticker ticker, Executor executor) {
        this.setting = new SettingSwitch<>(KEY, WriteStrategy.class, WriteStrategy.OLD_ONLY, jdbc, props.strategyRefreshAfter(),
                metrics, "entitlement.write.strategy", "strategy", (before, now) -> {
                    if (now == WriteStrategy.NEW_ONLY) {
                        log.warn("NEW_ONLY: PostgreSQL entitlements are no longer written; reads come from ScyllaDB");
                    }
                }, ticker, executor);
    }

    public WriteStrategy current() {
        return setting.current();
    }

    /** For whoever changed the row on this instance (tests, an operator tool); other instances follow within the interval. */
    public void invalidate() {
        setting.invalidate();
    }
}

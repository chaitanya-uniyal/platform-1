package com.platform1.discount.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.JdbcRuleCatalog;
import com.platform1.discount.rules.RuleCatalog;
import java.util.List;
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * In-JVM layer for rules. Rules are few (dozens), read on every request and change rarely, so the hot
 * path should do no I/O at all for them.
 *
 * <p>{@code refreshAfterWrite}: after the interval, the next read still returns the existing value
 * immediately and triggers an asynchronous reload, so no request ever waits for the database. If a
 * refresh fails, Caffeine keeps the old value, so a database blip degrades to "slightly stale rules",
 * not an outage. Trade-off: a rule change takes up to the refresh interval (plus one read) to be
 * visible on each instance; a pause or rollback is therefore not instantaneous. We accept that for
 * the latency win, and the interval is configurable.
 */
@Primary
@Component
public class CachedRuleCatalog implements RuleCatalog {

    private static final String KEY = "all";

    private final LoadingCache<String, List<DiscountRuleDefinition>> cache;

    @Autowired
    public CachedRuleCatalog(JdbcRuleCatalog delegate, RuleCacheProperties props) {
        this(delegate, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make refresh behaviour deterministic. */
    CachedRuleCatalog(RuleCatalog delegate, RuleCacheProperties props, Ticker ticker, Executor executor) {
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.refreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> delegate.allRules());
    }

    @Override
    public List<DiscountRuleDefinition> allRules() {
        return cache.get(KEY);
    }
}

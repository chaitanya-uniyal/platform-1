package com.platform1.discount.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.JdbcRuleCatalog;
import com.platform1.discount.rules.RuleCatalog;
import com.platform1.discount.rules.RulesEngine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *
 * <p><b>Invalid rules are not served.</b> Each loaded rule that is enabled is checked with its strategy's
 * {@code validate} (the same check experiment overrides get). An invalid one (say {@code "percent": "thirty"}) is
 * left out, logged at ERROR and counted in the {@code rules.invalid} gauge; the valid rules are still served. Before
 * the Initiative 1 audit an invalid rule failed at pricing time, a 500 for every user it matched. Trade-off: those
 * users now get the next rule in precedence (or none) until the rule is fixed, which the gauge must alert on.
 */
@Primary
@Component
public class CachedRuleCatalog implements RuleCatalog {

    private static final String KEY = "all";
    private static final Logger log = LoggerFactory.getLogger(CachedRuleCatalog.class);

    private final LoadingCache<String, List<DiscountRuleDefinition>> cache;
    private final AtomicInteger invalid = new AtomicInteger();

    @Autowired
    public CachedRuleCatalog(JdbcRuleCatalog delegate, RuleCacheProperties props, RulesEngine engine,
                             MeterRegistry metrics) {
        this(delegate, props, engine::validate, metrics, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make refresh behaviour deterministic. */
    CachedRuleCatalog(RuleCatalog delegate, RuleCacheProperties props, Consumer<DiscountRuleDefinition> validator,
                      MeterRegistry metrics, Ticker ticker, Executor executor) {
        Gauge.builder("rules.invalid", invalid, AtomicInteger::get)
                .description("Enabled rules left out of the last load because their params are invalid")
                .register(metrics);
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.refreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> servable(delegate.allRules(), validator));
    }

    private List<DiscountRuleDefinition> servable(List<DiscountRuleDefinition> rules,
                                                  Consumer<DiscountRuleDefinition> validator) {
        List<DiscountRuleDefinition> ok = new ArrayList<>(rules.size());
        int bad = 0;
        for (DiscountRuleDefinition rule : rules) {
            if (!rule.enabled()) {
                ok.add(rule);   // never served anyway (isActiveAt is false), so its params do not matter
                continue;
            }
            try {
                validator.accept(rule);
                ok.add(rule);
            } catch (RuntimeException e) {
                bad++;
                log.error("Rule {} is invalid and will not be served: {}", rule.ruleId(), e.getMessage());
            }
        }
        invalid.set(bad);
        return List.copyOf(ok);
    }

    @Override
    public List<DiscountRuleDefinition> allRules() {
        return cache.get(KEY);
    }
}

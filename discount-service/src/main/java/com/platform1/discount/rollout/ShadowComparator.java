package com.platform1.discount.rollout;

import com.platform1.discount.entitlement.Entitlement;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Shadow mode: the user already got the served (legacy) answer; compute the other path's answer in the background
 * and count disagreements.
 *
 * <p>Rules for a shadow, all enforced here: it never slows the served request (it runs on its own small pool), it
 * never fails it (every exception is caught and counted), it never piles up (a bounded queue; when it is full the
 * comparison is skipped and counted), and it has no side effects (callers pass pure functions: no exposure is
 * logged, nothing is written).
 *
 * <p>Metrics: {@code discount.shadow.comparisons} (all completed comparisons),
 * {@code discount.shadow.mismatch{reason}} (Prometheus {@code discount_shadow_mismatch_total}),
 * {@code discount.shadow.errors}, {@code discount.shadow.skipped}. The reason says which entitlement field the two
 * paths disagree on ({@code first_order}, {@code repeat_tier}) or {@code price} if the entitlements agree but the
 * prices do not. Mismatches are logged with the user ID, at most 10 per second.
 */
@Component
public class ShadowComparator {

    private static final Logger log = LoggerFactory.getLogger(ShadowComparator.class);
    private static final int MAX_LOGS_PER_SECOND = 10;

    private final Executor executor;
    private final MeterRegistry metrics;
    private final Counter comparisons, errors, skipped;
    private final AtomicLong logWindow = new AtomicLong();
    private final AtomicInteger logsInWindow = new AtomicInteger();

    @Autowired
    public ShadowComparator(RolloutProperties props, MeterRegistry metrics) {
        this(new ThreadPoolExecutor(props.shadowThreads(), props.shadowThreads(), 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(props.shadowQueue()), r -> {
                    Thread t = new Thread(r, "shadow-compare");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy()), metrics);
    }

    /** Test seam: a direct executor makes comparisons synchronous. */
    ShadowComparator(Executor executor, MeterRegistry metrics) {
        this.executor = executor;
        this.metrics = metrics;
        this.comparisons = metrics.counter("discount.shadow.comparisons");
        this.errors = metrics.counter("discount.shadow.errors");
        this.skipped = metrics.counter("discount.shadow.skipped");
    }

    /**
     * Never throws and never blocks.
     *
     * @param served       the entitlement and result the user was served
     * @param shadowLookup the other path's entitlement lookup (runs in the background)
     * @param price        the pure pricing function both paths share
     */
    public <R> void submit(String userId, Entitlement servedEntitlement, R servedResult,
                           Supplier<Entitlement> shadowLookup, Function<Entitlement, R> price) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        try {
            executor.execute(() -> {
                if (mdc != null) {
                    MDC.setContextMap(mdc);
                }
                try {
                    compare(userId, servedEntitlement, servedResult, shadowLookup, price);
                } finally {
                    MDC.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            skipped.increment();
        }
    }

    private <R> void compare(String userId, Entitlement served, R servedResult, Supplier<Entitlement> shadowLookup,
                             Function<Entitlement, R> price) {
        try {
            Entitlement shadow = shadowLookup.get();
            R shadowResult = price.apply(shadow);
            comparisons.increment();
            if (Objects.equals(servedResult, shadowResult)) {
                return;
            }
            String reason = served.firstOrderEligible() != shadow.firstOrderEligible() ? "first_order"
                    : served.repeatTier() != shadow.repeatTier() ? "repeat_tier" : "price";
            metrics.counter("discount.shadow.mismatch", "reason", reason).increment();
            if (mayLog()) {
                log.info("Shadow mismatch user={} reason={} served=[first_order={}, tier={}] shadow=[first_order={}, "
                                + "tier={}, version={}]", userId, reason, served.firstOrderEligible(), served.repeatTier(),
                        shadow.firstOrderEligible(), shadow.repeatTier(), shadow.version());
            }
        } catch (RuntimeException e) {
            errors.increment();
            if (mayLog()) {
                log.warn("Shadow comparison failed for user={}", userId, e);
            }
        }
    }

    private boolean mayLog() {
        long second = System.currentTimeMillis() / 1000;
        long window = logWindow.get();
        if (window != second && logWindow.compareAndSet(window, second)) {
            logsInWindow.set(0);
        }
        return logsInWindow.incrementAndGet() <= MAX_LOGS_PER_SECOND;
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        if (executor instanceof ThreadPoolExecutor pool) {
            pool.shutdown();
            pool.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}

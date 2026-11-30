package com.platform1.discount.rollout;

import com.platform1.discount.entitlement.Entitlement;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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
 * <p>What counts as a mismatch. The question being migrated is the user's entitlement, so a mismatch is counted when
 * the two entitlements disagree, <em>even if this page's prices happen to agree</em> (a campaign covering every item,
 * or no rule for these products, would otherwise hide the disagreement until the next page). Tag {@code reason}:
 * <ul>
 *   <li>{@code first_order}: the paths disagree on first-order eligibility;</li>
 *   <li>{@code repeat_tier}: they agree on that but not on the tier;</li>
 *   <li>{@code price}: the entitlements agree but the prices do not. Both paths share rules, request, instant and the
 *       pricing function, so this should never happen; it is an invariant check.</li>
 * </ul>
 * Tag {@code cause}: the legacy path deliberately keeps the old definition (every order counts), so some
 * disagreement is expected. The caller passes {@code expected}: the same order history re-read under the current
 * definition (ADR 0001). If the shadow equals it, the disagreement is {@code definition} (the documented change).
 * Otherwise the precomputed entitlement is read again {@code rollout.shadow-recheck-delay} later: if it has caught up
 * with {@code expected}, the cause is {@code lag} (the order's Kafka event had not been applied yet); if not,
 * {@code unexpected} (a real bug). Canary steps are gated on {@code cause=unexpected}. (Before the recheck, lag and
 * bugs were one series: Phase 7 open issue.) A {@code price} mismatch is always {@code unexpected}.
 *
 * <p>Rules for a shadow, all enforced here: it never slows the served request (it runs on its own small pool), it
 * never fails it (every exception is caught and counted), and it never piles up (a bounded queue; when it is full
 * the comparison is skipped and counted). It has no user-visible side effects: pricing is pure and no exposure is
 * logged. The shadow's lookup is {@code EntitlementReader.peek}: it uses a cache hit but never fills the cache, so the
 * canary's latency is measured cold, as the users it moves will see it (it used to warm the cache, Phase 7 open issue).
 *
 * <p>Metrics, all registered at start so that Prometheus sees every series at 0 before the first event
 * ({@code increase()} cannot count the first increment of a series that appears already at 1):
 * {@code discount.shadow.comparisons} (completed comparisons, counted after their mismatch, so a test that waits
 * for N comparisons sees every mismatch of those N, except lag/unexpected ones, which are counted at the recheck), {@code discount.shadow.mismatch{reason,cause}} (Prometheus
 * {@code discount_shadow_mismatch_total}), {@code discount.shadow.errors}, {@code discount.shadow.skipped}.
 * Mismatches are logged with the user ID, at most 10 per second.
 */
@Component
public class ShadowComparator {

    private static final Logger log = LoggerFactory.getLogger(ShadowComparator.class);
    private static final int MAX_LOGS_PER_SECOND = 10;
    static final String[] REASONS = {"first_order", "repeat_tier", "price"};
    static final String[] CAUSES = {"definition", "lag", "unexpected"};

    private final Executor executor;
    /** Runs a recheck after rollout.shadow-recheck-delay (a scheduler in production, immediate in tests). */
    private final Consumer<Runnable> recheckLater;
    private final Counter comparisons, errors, skipped;
    private final Map<String, Counter> mismatch = new HashMap<>();
    private final AtomicLong logWindow = new AtomicLong();
    private final AtomicInteger logsInWindow = new AtomicInteger();

    @Autowired
    public ShadowComparator(RolloutProperties props, MeterRegistry metrics) {
        this(new ThreadPoolExecutor(props.shadowThreads(), props.shadowThreads(), 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(props.shadowQueue()), r -> {
                    Thread t = new Thread(r, "shadow-compare");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy()), delayed(props), metrics);
    }

    /** Test seam: a direct executor makes comparisons synchronous, and rechecks run at once. */
    ShadowComparator(Executor executor, MeterRegistry metrics) {
        this(executor, Runnable::run, metrics);
    }

    ShadowComparator(Executor executor, Consumer<Runnable> recheckLater, MeterRegistry metrics) {
        this.executor = executor;
        this.recheckLater = recheckLater;
        this.comparisons = metrics.counter("discount.shadow.comparisons");
        this.errors = metrics.counter("discount.shadow.errors");
        this.skipped = metrics.counter("discount.shadow.skipped");
        for (String reason : REASONS) {
            for (String cause : CAUSES) {
                if (reason.equals("price") && !cause.equals("unexpected")) {
                    continue;   // equal entitlements: neither the definition nor lag can explain different prices
                }
                mismatch.put(reason + "/" + cause, metrics.counter("discount.shadow.mismatch", "reason", reason,
                        "cause", cause));
            }
        }
    }

    /**
     * Never throws and never blocks.
     *
     * @param served       the entitlement the user was served (legacy definition)
     * @param expected     what a correct shadow path should say: the served path's data under the current definition
     * @param servedResult the priced page the user was served
     * @param shadowLookup the other path's entitlement lookup (runs in the background)
     * @param price        the pure pricing function both paths share
     */
    public <R> void submit(String userId, Entitlement served, Entitlement expected, R servedResult,
                           Supplier<Entitlement> shadowLookup, Function<Entitlement, R> price) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        try {
            executor.execute(() -> {
                if (mdc != null) {
                    MDC.setContextMap(mdc);
                }
                try {
                    compare(userId, served, expected, servedResult, shadowLookup, price);
                } finally {
                    MDC.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            skipped.increment();
        }
    }

    private <R> void compare(String userId, Entitlement served, Entitlement expected, R servedResult,
                             Supplier<Entitlement> shadowLookup, Function<Entitlement, R> price) {
        try {
            Entitlement shadow = shadowLookup.get();
            boolean pricesDiffer = !Objects.equals(servedResult, price.apply(shadow));
            String reason = served.firstOrderEligible() != shadow.firstOrderEligible() ? "first_order"
                    : served.repeatTier() != shadow.repeatTier() ? "repeat_tier"
                    : pricesDiffer ? "price" : null;
            if (reason != null) {
                boolean definition = !reason.equals("price") && sameEntitlement(shadow, expected);
                if (!definition && !reason.equals("price")) {
                    // Possibly the precomputed path lagging behind the order (a Kafka event not applied yet): read it
                    // again later. Caught up = lag; still different = unexpected (a real bug).
                    recheckLater.accept(() -> recheck(userId, reason, served, expected, shadowLookup));
                    comparisons.increment();
                    return;
                }
                String cause = definition ? "definition" : "unexpected";
                mismatch.get(reason + "/" + cause).increment();
                if (mayLog()) {
                    log.info("Shadow mismatch user={} reason={} cause={} pricesDiffer={} served=[first_order={}, "
                                    + "tier={}] shadow=[first_order={}, tier={}, version={}] expected=[first_order={}, "
                                    + "tier={}]", userId, reason, cause, pricesDiffer, served.firstOrderEligible(),
                            served.repeatTier(), shadow.firstOrderEligible(), shadow.repeatTier(), shadow.version(),
                            expected.firstOrderEligible(), expected.repeatTier());
                }
            }
            comparisons.increment();   // last: once N comparisons are visible, so are their mismatches
        } catch (RuntimeException e) {
            errors.increment();
            if (mayLog()) {
                log.warn("Shadow comparison failed for user={}", userId, e);
            }
        }
    }

    private void recheck(String userId, String reason, Entitlement served, Entitlement expected,
                         Supplier<Entitlement> shadowLookup) {
        try {
            Entitlement now = shadowLookup.get();
            String cause = sameEntitlement(now, expected) ? "lag" : "unexpected";
            mismatch.get(reason + "/" + cause).increment();
            if (mayLog()) {
                log.info("Shadow mismatch user={} reason={} cause={} (after the recheck) served=[first_order={}, tier={}] "
                                + "shadow=[first_order={}, tier={}, version={}] expected=[first_order={}, tier={}]", userId,
                        reason, cause, served.firstOrderEligible(), served.repeatTier(), now.firstOrderEligible(),
                        now.repeatTier(), now.version(), expected.firstOrderEligible(), expected.repeatTier());
            }
        } catch (RuntimeException e) {
            errors.increment();
        }
    }

    /** One daemon thread that runs each recheck after the delay; bounded, so a flood of mismatches cannot pile up. */
    private static Consumer<Runnable> delayed(RolloutProperties props) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "shadow-recheck");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        long delay = props.shadowRecheckDelay().toMillis();
        int max = props.shadowQueue();
        return task -> {
            if (scheduler.getQueue().size() < max) {
                scheduler.schedule(task, delay, TimeUnit.MILLISECONDS);
            }
        };
    }

    /** The two fields pricing reads; version and timestamps are bookkeeping and differ by design. */
    private static boolean sameEntitlement(Entitlement a, Entitlement b) {
        return a.firstOrderEligible() == b.firstOrderEligible() && a.repeatTier() == b.repeatTier();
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

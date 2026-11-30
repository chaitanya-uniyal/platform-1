package com.platform1.discount.rollout;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * @param flagRefreshAfter how stale a flag may be on one instance. This sets the kill-switch delay: a rollback
 *                         reaches an instance about this long after its last load, plus the gap until its next
 *                         request and one reload (see {@link FeatureFlags}); not a hard bound.
 * @param shadowThreads    background threads that compute the shadow path
 * @param shadowQueue      shadow comparisons waiting for a thread; beyond this they are skipped (and counted)
 * @param shadowRecheckDelay an entitlement mismatch the definition change does not explain is read again this long
 *                         later: if the precomputed path has caught up by then it was consumer lag ({@code cause=lag}),
 *                         otherwise {@code cause=unexpected}. Longer than normal consumer lag (milliseconds)
 */
@ConfigurationProperties(prefix = "rollout")
public record RolloutProperties(Duration flagRefreshAfter, Integer shadowThreads, Integer shadowQueue,
                                Duration shadowRecheckDelay) {

    @ConstructorBinding   // two constructors: Spring binds through this one
    public RolloutProperties {
        flagRefreshAfter = flagRefreshAfter == null ? Duration.ofSeconds(5) : flagRefreshAfter;
        shadowThreads = shadowThreads == null ? 2 : shadowThreads;
        shadowQueue = shadowQueue == null ? 1_000 : shadowQueue;
        shadowRecheckDelay = shadowRecheckDelay == null ? Duration.ofSeconds(10) : shadowRecheckDelay;
        if (flagRefreshAfter.isZero() || flagRefreshAfter.isNegative() || shadowThreads < 1 || shadowQueue < 1) {
            throw new IllegalArgumentException("rollout.*: durations and sizes must be positive");
        }
        if (shadowRecheckDelay.isNegative()) {
            throw new IllegalArgumentException("rollout.shadow-recheck-delay must not be negative");
        }
    }

    public RolloutProperties(Duration flagRefreshAfter, Integer shadowThreads, Integer shadowQueue) {
        this(flagRefreshAfter, shadowThreads, shadowQueue, null);
    }
}

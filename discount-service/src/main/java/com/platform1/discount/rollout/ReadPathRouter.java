package com.platform1.discount.rollout;

import org.springframework.stereotype.Component;

/**
 * Decides, per request, which read path serves the user. Rollout plan, all by changing one row:
 * <ol>
 *   <li>{@code rollout_pct=0, shadow=true}: everyone gets the legacy answer; the new path runs in the background and
 *       disagreements are counted ({@code discount_shadow_mismatch_total}).</li>
 *   <li>Canary {@code 1 → 5 → 25 → 50 → 100}: that share of users (by hash bucket) is served by the new path; the
 *       rest stay on legacy, still shadowed. Watch latency, errors and the mismatch rate at every step.</li>
 *   <li>Rollback at any step: {@code rollout_pct=0}. It is a config flip, never a redeploy.</li>
 * </ol>
 */
@Component
public class ReadPathRouter {

    public enum Route {
        /** Served from precomputed entitlements. */
        PRECOMPUTED,
        /** Served by asking the order service. */
        LEGACY,
        /** Served by legacy; the precomputed answer is computed in the background and compared. */
        LEGACY_WITH_SHADOW
    }

    private final FeatureFlags flags;

    public ReadPathRouter(FeatureFlags flags) {
        this.flags = flags;
    }

    public Route route(String userId) {
        FlagState state = flags.state(Flag.PRECOMPUTED_READ_PATH);
        if (state.includes(userId, Flag.PRECOMPUTED_READ_PATH)) {
            return Route.PRECOMPUTED;
        }
        return state.shadow() ? Route.LEGACY_WITH_SHADOW : Route.LEGACY;
    }
}

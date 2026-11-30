package com.platform1.discount.entitlement;

import java.util.Optional;

/** Read side of the entitlement store. Empty means the user has never been seen (treated as new). */
public interface EntitlementReader {
    Optional<Entitlement> find(String userId);

    /**
     * The same answer without side effects on a cache: for the shadow path, which must not warm the cache for users
     * the new path does not serve yet (that made the canary's latency look warm, Phase 7 open issue).
     */
    default Optional<Entitlement> peek(String userId) {
        return find(userId);
    }
}

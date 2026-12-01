package com.platform1.discount.entitlement;

import java.util.Optional;

/**
 * Where the cache loads an entitlement from on a miss. During the migration that is PostgreSQL or ScyllaDB, chosen per
 * user by the read cutover. The cache asks {@link #storeFor} first and keys its entry by the answer, so an entry
 * cached from one store is never served after the user moved to the other (the rollback must not wait for the TTL).
 */
public interface EntitlementSource {

    /** The store this user's reads go to now. */
    SourceStore storeFor(String userId);

    /** Reads {@code userId} from {@code store} (or a fallback, see the implementation). Empty: never seen (treated as new). */
    Optional<Entitlement> load(String userId, SourceStore store);
}

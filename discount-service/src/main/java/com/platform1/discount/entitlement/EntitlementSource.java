package com.platform1.discount.entitlement;

import java.util.Optional;

/**
 * Where the cache loads an entitlement from on a miss: the store behind it. During the migration that is PostgreSQL
 * or ScyllaDB, chosen per user by the read cutover; the cache does not know which.
 */
@FunctionalInterface
public interface EntitlementSource {

    /** Empty means the user has never been seen (treated as new). */
    Optional<Entitlement> load(String userId);
}

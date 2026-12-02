package com.platform1.discount.migration.entitlement;

import java.time.Instant;
import java.util.Set;

/**
 * One entitlement as stored, the same columns in PostgreSQL and ScyllaDB: the unit the migration copies and the
 * parity checker compares. A plain value, independent of discount-service's domain classes.
 *
 * @param version the producer's per-user version, at least 1 (0 means "never seen" and is never stored)
 */
public record EntitlementRow(
        String userId,
        boolean firstOrderEligible,
        String repeatTier,
        long version,
        Instant updatedAt) {

    private static final Set<String> TIERS = Set.of("NONE", "BRONZE", "SILVER", "GOLD");

    public EntitlementRow {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        if (repeatTier == null || !TIERS.contains(repeatTier)) {
            throw new IllegalArgumentException("repeatTier must be one of " + TIERS + ", was " + repeatTier);
        }
        if (version < 1) {
            throw new IllegalArgumentException("version must be >= 1, was " + version);
        }
        if (updatedAt == null) {   // IllegalArgumentException for every invalid row: readers report it as INVALID_IN_NEW
            throw new IllegalArgumentException("updatedAt must not be null");
        }
    }
}

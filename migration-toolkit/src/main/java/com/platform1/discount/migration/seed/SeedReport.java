package com.platform1.discount.migration.seed;

import java.time.Duration;

/**
 * What one seed run did.
 *
 * @param deletedEntitlements rows of the previous synthetic population removed (0 unless replace)
 * @param entitlements        entitlement rows written
 * @param knownUsers          known_users rows written
 * @param copyTime            the transaction: delete, both COPYs and the commit
 * @param vacuumTime          VACUUM ANALYZE afterwards (fresh planner statistics, dead rows of a replace removed)
 */
public record SeedReport(
        long deletedEntitlements,
        long entitlements,
        long knownUsers,
        Duration copyTime,
        Duration vacuumTime) {

    public long rowsPerSecond() {
        long ms = Math.max(1, copyTime.toMillis());
        return (entitlements + knownUsers) * 1000 / ms;
    }
}

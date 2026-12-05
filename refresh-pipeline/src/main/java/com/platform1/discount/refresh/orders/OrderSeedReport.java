package com.platform1.discount.refresh.orders;

import java.time.Duration;

/**
 * What one order-history seed did.
 *
 * @param users        users whose history was written
 * @param orders       order rows written
 * @param replacedRows rows of the previous history removed (0 unless replace)
 * @param copyTime     the transaction: checks, optional truncate, the COPY and the commit
 * @param vacuumTime   VACUUM ANALYZE afterwards (planner statistics for the pipeline's range scans)
 */
public record OrderSeedReport(long users, long orders, long replacedRows, Duration copyTime, Duration vacuumTime) {

    public long rowsPerSecond() {
        return orders * 1000 / Math.max(1, copyTime.toMillis());
    }
}

package com.platform1.discount.refresh.oldjob;

import java.time.Duration;

/**
 * What one run of the old job did.
 *
 * @param users        users recomputed (one entitlement each)
 * @param orders       order rows read
 * @param written      entitlement rows inserted or overwritten
 * @param skippedNewer users whose stored row had a higher version than their history (left as they were)
 * @param duration     the whole run
 */
public record OldJobReport(long users, long orders, long written, long skippedNewer, Duration duration) {

    public long usersPerSecond() {
        return users * 1000 / Math.max(1, duration.toMillis());
    }
}

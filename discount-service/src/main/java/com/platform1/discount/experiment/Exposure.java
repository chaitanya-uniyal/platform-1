package com.platform1.discount.experiment;

import java.time.Instant;

/** One "user saw this variant" event. {@code ts} is when the user was assigned, not when the row was written. */
public record Exposure(String userId, String experimentId, String variant, Instant ts) {

    String dedupeKey() {
        return experimentId + Bucketing.SEPARATOR + userId;
    }
}

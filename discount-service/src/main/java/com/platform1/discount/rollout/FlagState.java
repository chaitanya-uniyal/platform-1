package com.platform1.discount.rollout;

import com.platform1.discount.experiment.Bucketing;

/**
 * One flag's setting.
 *
 * <p>A user is in the rollout if {@code bucket(userId, flagKey) < rolloutPct}, with the same Murmur3 bucketing as
 * experiments. The flag key is the salt, so rollout membership is independent of any experiment's arms. The rule is
 * monotonic: raising the percentage only adds users, so nobody flips back and forth during a ramp, and lowering it
 * to 0 (the rollback) removes everyone.
 */
public record FlagState(int rolloutPct, boolean shadow) {

    public FlagState {
        if (rolloutPct < 0 || rolloutPct > 100) {
            throw new IllegalArgumentException("rollout_pct must be 0-100: " + rolloutPct);
        }
    }

    public boolean includes(String userId, Flag flag) {
        return Bucketing.bucket(userId, flag.key()) < rolloutPct;
    }
}

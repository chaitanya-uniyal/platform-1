package com.platform1.discount.rollout;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Test helper: changes flags in the database and keeps the shared context's flag cache in step. */
public final class Flags {

    private final JdbcClient jdbc;
    private final FeatureFlags flags;

    public Flags(JdbcClient jdbc, FeatureFlags flags) {
        this.jdbc = jdbc;
        this.flags = flags;
    }

    public void set(Flag flag, int rolloutPct, boolean shadow) {
        jdbc.sql("UPDATE feature_flags SET rollout_pct = :p, shadow = :s, updated_at = now() WHERE flag_key = :k")
                .param("p", rolloutPct).param("s", shadow).param("k", flag.key()).update();
        flags.invalidate();
    }

    /** Back to the migration's seed, so other tests in the shared context see the default path. */
    public void reset() {
        set(Flag.PRECOMPUTED_READ_PATH, 100, false);
    }
}

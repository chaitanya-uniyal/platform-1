package com.platform1.discount.rollout;

/**
 * Every flag the code reads, with the state used when its row is missing. The fallback is the path production runs
 * today, not "off": deleting a row must not silently move all traffic to a different code path.
 */
public enum Flag {

    /** Serve evaluate from precomputed entitlements (new) instead of asking the order service (legacy). */
    PRECOMPUTED_READ_PATH("precomputed-read-path", new FlagState(100, false)),

    /**
     * Initiative 2, Phase 6: read entitlements from ScyllaDB (new store) instead of PostgreSQL. The fallback is 0:
     * PostgreSQL is the store every instance read before the migration. Guarded by Flyway V12.
     */
    NEW_STORE_READS("new-store-reads", new FlagState(0, false));

    private final String key;
    private final FlagState fallback;

    Flag(String key, FlagState fallback) {
        this.key = key;
        this.fallback = fallback;
    }

    public String key() {
        return key;
    }

    public FlagState fallback() {
        return fallback;
    }
}

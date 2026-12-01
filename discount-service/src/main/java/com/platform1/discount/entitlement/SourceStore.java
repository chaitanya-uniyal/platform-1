package com.platform1.discount.entitlement;

/**
 * The store an entitlement read comes from during the migration (Initiative 2). It is also the cache namespace: an
 * answer is cached under the store it came from, so moving a user between stores (a cutover step, a rollback) never
 * serves an answer cached from the other store.
 */
public enum SourceStore {
    /** The original store (PostgreSQL). */
    POSTGRES,
    /** The new store (ScyllaDB). */
    SCYLLA;

    /** Metric tag value. */
    public String tag() {
        return name().toLowerCase();
    }
}

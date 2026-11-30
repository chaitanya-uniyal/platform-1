package com.platform1.discount.migration.bench;

import com.platform1.discount.migration.entitlement.EntitlementRow;

/** The two operations of the entitlement workload, against one candidate store. Calls block until the store answers. */
public interface StoreClient extends AutoCloseable {

    /** Point read by key; returns whether a row was found. */
    boolean read(String userId);

    /** "Apply only if newer" upsert, the way each store does it. */
    void write(EntitlementRow row);

    String name();

    @Override
    void close();
}

package com.platform1.discount.migration.entitlement;

import java.util.concurrent.CompletionStage;

/** Writes one entitlement "if newer", asynchronously. Implemented by the ScyllaDB store; tests wrap it to inject failures. */
@FunctionalInterface
public interface EntitlementWriter {

    CompletionStage<Void> upsertAsync(EntitlementRow row);
}

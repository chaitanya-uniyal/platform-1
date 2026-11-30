package com.platform1.discount.migration.entitlement;

import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.util.Optional;

/**
 * How one entitlement compares between the old store (PostgreSQL) and the new one (ScyllaDB). Each class has a
 * different likely cause, so a mismatch report says where to look. updated_at is compared at CQL precision
 * (milliseconds, {@link ScyllaEntitlementStore#toCqlPrecision}): the migration's one deliberate conversion.
 */
public final class RowComparison {

    public enum Difference {
        /** Same version and content. */
        EQUAL,
        /** In PostgreSQL only: not backfilled yet, a lost outbox delivery, or a row inserted behind the backfill cursor. */
        MISSING_IN_NEW,
        /** ScyllaDB has an older version: a dual write that has not arrived (outbox backlog) or was lost. */
        STALE_IN_NEW,
        /** ScyllaDB has a newer version: expected while ScyllaDB is primary and PostgreSQL lags, otherwise a bug. */
        NEWER_IN_NEW,
        /** Same version, different content: a writer broke "one version = one content", or the data was corrupted. */
        SAME_VERSION_DIFFERENT
    }

    private RowComparison() {
    }

    public static Difference compare(EntitlementRow old, Optional<EntitlementRow> neu) {
        if (neu.isEmpty()) {
            return Difference.MISSING_IN_NEW;
        }
        EntitlementRow n = neu.get();
        if (n.version() < old.version()) {
            return Difference.STALE_IN_NEW;
        }
        if (n.version() > old.version()) {
            return Difference.NEWER_IN_NEW;
        }
        return atCqlPrecision(old).equals(n) ? Difference.EQUAL : Difference.SAME_VERSION_DIFFERENT;
    }

    public static EntitlementRow atCqlPrecision(EntitlementRow r) {
        return new EntitlementRow(r.userId(), r.firstOrderEligible(), r.repeatTier(), r.version(),
                ScyllaEntitlementStore.toCqlPrecision(r.updatedAt()));
    }
}

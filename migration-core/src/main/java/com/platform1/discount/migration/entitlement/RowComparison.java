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
        SAME_VERSION_DIFFERENT,
        /**
         * In ScyllaDB only. Nothing deletes entitlements (Phase 2), so while PostgreSQL is written this is a bug: a
         * writer that skipped PostgreSQL, a stray test or tool write, or a row deleted in PostgreSQL by hand. Only a
         * scan driven by ScyllaDB can find it.
         */
        MISSING_IN_OLD,
        /**
         * ScyllaDB holds a row that is not a valid entitlement at all (version below 1, an unknown tier, no
         * updated_at): written outside the write path (a hand-typed fix, a buggy tool) or corrupted. Assigned by the
         * readers when a row cannot be mapped, never by {@link #compare}; reported, never repaired (I2 Phase 8, drill 3:
         * one such row made parity-scan and reconcile crash before this class existed).
         */
        INVALID_IN_NEW;

        /** Every class except {@link #EQUAL}. */
        public boolean isMismatch() {
            return this != EQUAL;
        }
    }

    private RowComparison() {
    }

    public static Difference compare(EntitlementRow old, Optional<EntitlementRow> neu) {
        return compare(Optional.of(old), neu);
    }

    /** The general form: either side may be absent (a key looked up in both stores and found in neither is EQUAL). */
    public static Difference compare(Optional<EntitlementRow> oldRow, Optional<EntitlementRow> neu) {
        if (oldRow.isEmpty()) {
            return neu.isEmpty() ? Difference.EQUAL : Difference.MISSING_IN_OLD;
        }
        EntitlementRow old = oldRow.get();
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

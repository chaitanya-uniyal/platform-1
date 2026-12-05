package com.platform1.discount.refresh.process;

import com.platform1.discount.refresh.compute.RecomputedEntitlement;
import java.util.Objects;

/**
 * Does a refresh of {@code cycleId} CHANGE the stored row? The same rule as {@link RangeProcessor#UPSERT_SQL}'s WHERE,
 * in Java, so a batch can leave out unchanged rows before it sends anything: an upsert whose WHERE skips the update
 * still LOCKS the conflicting row, and a row lock rewrites the row's header (a dirty page and a WAL record; measured in
 * I3a Phase 5: 616 MB of WAL for a cycle that changed nothing). The SQL WHERE stays the authority: if an order event
 * changes a row between this check and the upsert, the database decides.
 */
public final class WriteRule {

    /** The stored row, as far as the rule needs it. {@code refreshCycleId} null = never changed by a refresh. */
    public record Stored(boolean firstOrderEligible, String repeatTier, long version, Long refreshCycleId) {
    }

    private WriteRule() {
    }

    /** @param stored null when the user has no row yet (an insert) */
    public static boolean changes(Stored stored, RecomputedEntitlement computed, long cycleId) {
        if (stored == null || stored.version() < computed.version()) {
            return true;
        }
        if (stored.version() > computed.version()) {
            return false;   // an order event made the row newer than the history
        }
        boolean sameContent = stored.firstOrderEligible() == computed.firstOrderEligible()
                && Objects.equals(stored.repeatTier(), computed.repeatTier());
        long stamp = stored.refreshCycleId() == null ? 0 : stored.refreshCycleId();
        return !sameContent && stamp <= cycleId;
    }
}

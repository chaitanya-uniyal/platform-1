package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Compares entitlements between the stores, a batch at a time, for every user of the comparison (the full scan, the
 * sampler, the recheck, the reconcile sweep), so they can never disagree about what "different" means.
 *
 * <p>PostgreSQL is always read before ScyllaDB when both are read fresh. During dual writes a row can change between
 * the two reads, so any single comparison can be wrong for a moment; that is what the recheck is for (see
 * {@link ParityScan}).
 */
public final class ParityComparer {

    /** One compared key: its class and both sides as they were read. */
    public record Finding(String userId, Difference difference, Optional<EntitlementRow> old, Optional<EntitlementRow> neu) {
    }

    private final OldStoreReader old;
    private final ScyllaEntitlementStore neu;

    public ParityComparer(OldStoreReader old, ScyllaEntitlementStore neu) {
        this.old = old;
        this.neu = neu;
    }

    /** Rows just read from PostgreSQL: look each one up in ScyllaDB (all lookups in flight at once). */
    public List<Finding> fromOld(List<EntitlementRow> rows) {
        List<CompletableFuture<Optional<EntitlementRow>>> lookups = rows.stream()
                .map(r -> neu.findAsync(r.userId()).toCompletableFuture()).toList();
        List<Finding> findings = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            EntitlementRow o = rows.get(i);
            Optional<EntitlementRow> n = lookups.get(i).join();
            findings.add(new Finding(o.userId(), RowComparison.compare(o, n), Optional.of(o), n));
        }
        return findings;
    }

    /** Rows just read from ScyllaDB: look them up in PostgreSQL (one statement). */
    public List<Finding> fromNew(List<EntitlementRow> rows) {
        Map<String, EntitlementRow> found = old.find(rows.stream().map(EntitlementRow::userId).toList());
        List<Finding> findings = new ArrayList<>(rows.size());
        for (EntitlementRow n : rows) {
            Optional<EntitlementRow> o = Optional.ofNullable(found.get(n.userId()));
            findings.add(new Finding(n.userId(), RowComparison.compare(o, Optional.of(n)), o, Optional.of(n)));
        }
        return findings;
    }

    /** Both stores read again for these keys, PostgreSQL first. */
    public List<Finding> recheck(Collection<String> keys) {
        Map<String, EntitlementRow> found = old.find(keys);
        List<String> ordered = List.copyOf(keys);
        List<CompletableFuture<Optional<EntitlementRow>>> lookups = ordered.stream()
                .map(k -> neu.findAsync(k).toCompletableFuture()).toList();
        List<Finding> findings = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            Optional<EntitlementRow> o = Optional.ofNullable(found.get(ordered.get(i)));
            Optional<EntitlementRow> n = lookups.get(i).join();
            findings.add(new Finding(ordered.get(i), RowComparison.compare(o, n), o, n));
        }
        return findings;
    }
}

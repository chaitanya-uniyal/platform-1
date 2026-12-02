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
import java.util.concurrent.CompletionException;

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

    /** A ScyllaDB lookup: the row, or "a row is there but it is not a valid entitlement". */
    private record Lookup(Optional<EntitlementRow> row, boolean invalid) {
        Difference against(Optional<EntitlementRow> old) {
            return invalid ? Difference.INVALID_IN_NEW : RowComparison.compare(old, row);
        }
    }

    private final OldStoreReader old;
    private final ScyllaEntitlementStore neu;

    public ParityComparer(OldStoreReader old, ScyllaEntitlementStore neu) {
        this.old = old;
        this.neu = neu;
    }

    /** Rows just read from PostgreSQL: look each one up in ScyllaDB (all lookups in flight at once). */
    public List<Finding> fromOld(List<EntitlementRow> rows) {
        List<CompletableFuture<Lookup>> lookups = rows.stream().map(r -> lookup(r.userId())).toList();
        List<Finding> findings = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            EntitlementRow o = rows.get(i);
            Lookup n = lookups.get(i).join();
            findings.add(new Finding(o.userId(), n.against(Optional.of(o)), Optional.of(o), n.row()));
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

    /** Keys whose ScyllaDB row could not be mapped while scanning ScyllaDB: INVALID_IN_NEW, with PostgreSQL's row. */
    public List<Finding> invalidInNew(Collection<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        Map<String, EntitlementRow> found = old.find(keys);
        return keys.stream().map(k -> new Finding(k, Difference.INVALID_IN_NEW, Optional.ofNullable(found.get(k)),
                Optional.<EntitlementRow>empty())).toList();
    }

    /** Both stores read again for these keys, PostgreSQL first. */
    public List<Finding> recheck(Collection<String> keys) {
        Map<String, EntitlementRow> found = old.find(keys);
        List<String> ordered = List.copyOf(keys);
        List<CompletableFuture<Lookup>> lookups = ordered.stream().map(this::lookup).toList();
        List<Finding> findings = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            Optional<EntitlementRow> o = Optional.ofNullable(found.get(ordered.get(i)));
            Lookup n = lookups.get(i).join();
            findings.add(new Finding(ordered.get(i), n.against(o), o, n.row()));
        }
        return findings;
    }

    /** A row that fails EntitlementRow's checks is a finding, not a failure of the whole comparison. */
    private CompletableFuture<Lookup> lookup(String key) {
        return neu.findAsync(key).toCompletableFuture().handle((row, error) -> {
            if (error == null) {
                return new Lookup(row, false);
            }
            Throwable cause = error instanceof CompletionException ? error.getCause() : error;
            if (cause instanceof IllegalArgumentException) {
                return new Lookup(Optional.empty(), true);
            }
            throw new CompletionException(cause);
        });
    }
}

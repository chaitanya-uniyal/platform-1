package com.platform1.discount.migration.reconcile;

import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.parity.ParityComparer;
import com.platform1.discount.migration.parity.ParityComparer.Finding;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The reconciliation sweep: walks every PostgreSQL entitlement in key order, looks each page up in ScyllaDB, classifies
 * every row ({@link RowComparison}) and repairs divergence by moving the HIGHER version to the side that lacks it:
 * <ul>
 *   <li>missing or stale in ScyllaDB: write the PostgreSQL row to ScyllaDB ({@code USING TIMESTAMP = version});</li>
 *   <li>newer in ScyllaDB: write the ScyllaDB row to PostgreSQL ({@code ON CONFLICT ... WHERE version < new});</li>
 *   <li>same version, different content: REPORTED, never repaired: which side is right is a human decision.</li>
 * </ul>
 * Both stores reject anything older than what they hold, so a repair can never move a row backwards, whichever store
 * is primary and whatever writes race with the sweep. Dry run by default: report only.
 *
 * <p>Limits: rows that exist ONLY in ScyllaDB are not visited (the walk is driven by PostgreSQL); {@code parity-scan}
 * finds them, and they are not repaired here either (nothing deletes entitlements, so such a row is a bug to look at).
 * One pass, no checkpoint: a re-run starts over (it is idempotent). The comparison is {@link ParityComparer}'s, the
 * same as the parity checker's.
 */
public final class ReconcileJob {

    /** discount-service's EntitlementRepository statement: apply only if newer. */
    static final String UPSERT_IF_NEWER = """
            INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE
               SET first_order_eligible = EXCLUDED.first_order_eligible, repeat_tier = EXCLUDED.repeat_tier,
                   version = EXCLUDED.version, updated_at = EXCLUDED.updated_at
             WHERE entitlements.version < EXCLUDED.version
            """;
    private static final Logger log = LoggerFactory.getLogger(ReconcileJob.class);
    private static final int REPORTED = 10;

    /**
     * @param repairedNew  rows now EQUAL after their repair was written to ScyllaDB (re-read, not "writes sent")
     * @param unrepairable repairs written to ScyllaDB that did not take (re-read still different): for example a row
     *                     shadowed by a plain DELETE's tombstone. A person must look at these
     */
    public record Report(long scanned, Map<Difference, Long> found, long repairedNew, long repairedOld, long unrepairable,
                         boolean dryRun) {
        public long count(Difference d) {
            return found.getOrDefault(d, 0L);
        }

        public String line() {
            return "RESULT reconcile scanned=" + scanned + " equal=" + count(Difference.EQUAL)
                    + " missingInNew=" + count(Difference.MISSING_IN_NEW) + " staleInNew=" + count(Difference.STALE_IN_NEW)
                    + " newerInNew=" + count(Difference.NEWER_IN_NEW) + " sameVersionDifferent=" + count(Difference.SAME_VERSION_DIFFERENT)
                    + " repairedNew=" + repairedNew + " repairedOld=" + repairedOld + " unrepairable=" + unrepairable
                    + " dryRun=" + dryRun;
        }
    }

    private final SourcePager pager;
    private final ParityComparer comparer;
    private final DataSource source;
    private final ScyllaEntitlementStore target;
    private final RateLimiter limiter;
    private final int pageSize;

    public ReconcileJob(SourcePager pager, ParityComparer comparer, DataSource source, ScyllaEntitlementStore target,
                        RateLimiter limiter, int pageSize) {
        this.pager = pager;
        this.comparer = comparer;
        this.source = source;
        this.target = target;
        this.limiter = limiter;
        this.pageSize = pageSize;
    }

    public Report run(boolean dryRun) {
        Map<Difference, Long> found = new EnumMap<>(Difference.class);
        long scanned = 0;
        long repairedNew = 0;
        long repairedOld = 0;
        long unrepairable = 0;
        for (List<EntitlementRow> page = pager.page(SourcePager.START, pageSize); !page.isEmpty();
             page = pager.page(page.get(page.size() - 1).userId(), pageSize)) {
            limiter.acquire(page.size());
            List<EntitlementRow> toNew = new ArrayList<>();
            List<EntitlementRow> toOld = new ArrayList<>();
            for (Finding f : comparer.fromOld(page)) {
                long n = found.merge(f.difference(), 1L, Long::sum);
                switch (f.difference()) {
                    case MISSING_IN_NEW, STALE_IN_NEW -> toNew.add(f.old().orElseThrow());
                    case NEWER_IN_NEW -> toOld.add(f.neu().orElseThrow());
                    case SAME_VERSION_DIFFERENT -> {
                        if (n <= REPORTED) {
                            log.warn("same version, different content (not repaired): postgres={} scylla={}",
                                    f.old().orElseThrow(), f.neu().orElseThrow());
                        }
                    }
                    case EQUAL -> { }
                    case MISSING_IN_OLD -> throw new IllegalStateException("a PostgreSQL row cannot be missing in PostgreSQL");
                }
            }
            scanned += page.size();
            if (!dryRun) {
                CompletableFuture.allOf(toNew.stream().map(r -> target.upsertAsync(r).toCompletableFuture())
                        .toArray(CompletableFuture[]::new)).join();
                if (!toNew.isEmpty()) {
                    // Count what took, not what was sent: a write can be shadowed (a tombstone with a higher timestamp).
                    for (Finding f : comparer.recheck(toNew.stream().map(EntitlementRow::userId).toList())) {
                        if (f.difference().isMismatch()) {
                            unrepairable++;
                            log.warn("repair did not take (still {}): {}", f.difference(), f.userId());
                        } else {
                            repairedNew++;
                        }
                    }
                }
                repairedOld += writeOld(toOld);
            }
        }
        Report report = new Report(scanned, found, repairedNew, repairedOld, unrepairable, dryRun);
        log.info(report.line());
        return report;
    }

    /** @return rows PostgreSQL accepted (a concurrent newer write there wins, as it should) */
    private long writeOld(List<EntitlementRow> rows) {
        if (rows.isEmpty()) {
            return 0;
        }
        try (Connection c = source.getConnection(); PreparedStatement s = c.prepareStatement(UPSERT_IF_NEWER)) {
            for (EntitlementRow r : rows) {
                s.setString(1, r.userId());
                s.setBoolean(2, r.firstOrderEligible());
                s.setString(3, r.repeatTier());
                s.setLong(4, r.version());
                s.setTimestamp(5, Timestamp.from(r.updatedAt()));
                s.addBatch();
            }
            long applied = 0;
            for (int n : s.executeBatch()) {
                applied += n;
            }
            return applied;
        } catch (SQLException e) {
            throw new IllegalStateException("repairing PostgreSQL failed: " + e.getMessage(), e);
        }
    }
}

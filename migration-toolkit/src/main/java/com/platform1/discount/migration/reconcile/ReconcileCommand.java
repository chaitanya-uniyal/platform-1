package com.platform1.discount.migration.reconcile;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.backfill.BackfillProperties;
import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.parity.OldStoreReader;
import com.platform1.discount.migration.parity.ParityComparer;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code reconcile}: the sweep that finds and repairs divergence between the stores ({@link ReconcileJob}).
 * {@code --reconcile.repair=true} writes the repairs; without it, a dry run that only reports. Paging and the rate limit
 * reuse the backfill settings ({@code backfill.page-size}, {@code backfill.rows-per-second}). Repairs flow only in the
 * directions the current write strategy allows ({@link ReconcileJob.Directions}, read from {@code migration_settings};
 * no row means OLD_ONLY; {@code --reconcile.to-old=true} also copies newer ScyllaDB rows to PostgreSQL after a person checked
 * them). Exit 0 when nothing is left different after the run (repairs included), 1 otherwise (a
 * same-version conflict or a row ahead of the source of truth always needs a person).
 */
@Component
public class ReconcileCommand implements ToolkitCommand {

    private final BackfillProperties backfill;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;
    private final boolean repair;
    private final boolean toOld;

    public ReconcileCommand(BackfillProperties backfill, ScyllaProperties scylla, DataSource dataSource,
                            ObjectProvider<CqlSession> session, @Value("${reconcile.repair:false}") boolean repair,
                            @Value("${reconcile.to-old:false}") boolean toOld) {
        this.toOld = toOld;
        this.backfill = backfill;
        this.scylla = scylla;
        this.dataSource = dataSource;
        this.session = session;
        this.repair = repair;
    }

    @Override
    public String name() {
        return "reconcile";
    }

    @Override
    public String description() {
        return "find divergence between PostgreSQL and ScyllaDB; --reconcile.repair=true repairs it (higher version wins)";
    }

    @Override
    public int run() {
        ScyllaEntitlementStore target = new ScyllaEntitlementStore(session.getObject(), scylla.keyspace());
        ParityComparer comparer = new ParityComparer(new OldStoreReader(dataSource, backfill.queryTimeoutSeconds()), target);
        ReconcileJob.Report r = new ReconcileJob(new SourcePager(dataSource, backfill.queryTimeoutSeconds()), comparer,
                dataSource, target, new RateLimiter(backfill.rowsPerSecond()), backfill.pageSize(),
                directions()).run(!repair);
        long unrepaired = r.count(Difference.SAME_VERSION_DIFFERENT) + r.unrepairable() + r.notRepaired() + (repair ? 0
                : r.count(Difference.MISSING_IN_NEW) + r.count(Difference.STALE_IN_NEW) + r.count(Difference.NEWER_IN_NEW));
        return unrepaired == 0 ? OK : FAILED;
    }

    ReconcileJob.Directions directions() {
        ReconcileJob.Directions d = ReconcileJob.Directions.forStrategy(writeStrategy());
        return toOld ? d.allowingToOld() : d;
    }

    /** The write strategy in force (discount-service's row); OLD_ONLY if the database predates it. */
    String writeStrategy() {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'");
             ResultSet rs = s.executeQuery()) {
            return rs.next() ? rs.getString(1) : "OLD_ONLY";
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState())) {   // undefined_table: discount-service's V8 has not run here
                return "OLD_ONLY";
            }
            throw new IllegalStateException("reading the write strategy failed: " + e.getMessage(), e);
        }
    }
}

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
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code reconcile}: the sweep that finds and repairs divergence between the stores ({@link ReconcileJob}).
 * {@code --reconcile.repair=true} writes the repairs; without it, a dry run that only reports. Paging and the rate limit
 * reuse the backfill settings ({@code backfill.page-size}, {@code backfill.rows-per-second}). Exit 0 when nothing is
 * left different after the run (repairs included), 1 otherwise (a same-version conflict always needs a person).
 */
@Component
public class ReconcileCommand implements ToolkitCommand {

    private final BackfillProperties backfill;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;
    private final boolean repair;

    public ReconcileCommand(BackfillProperties backfill, ScyllaProperties scylla, DataSource dataSource,
                            ObjectProvider<CqlSession> session, @Value("${reconcile.repair:false}") boolean repair) {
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
                dataSource, target, new RateLimiter(backfill.rowsPerSecond()), backfill.pageSize()).run(!repair);
        long unrepaired = r.count(Difference.SAME_VERSION_DIFFERENT) + r.unrepairable() + (repair ? 0
                : r.count(Difference.MISSING_IN_NEW) + r.count(Difference.STALE_IN_NEW) + r.count(Difference.NEWER_IN_NEW));
        return unrepaired == 0 ? OK : FAILED;
    }
}

package com.platform1.discount.migration.parity;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.metrics.MetricsEndpoint;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** {@code parity-scan}: the full scan ({@link ParityScan}). Exit 0 = PASS (nothing different after the recheck), 1 = FAIL. */
@Component
public class ParityScanCommand implements ToolkitCommand {

    private final ParityProperties properties;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;
    private final MeterRegistry registry;
    private final MetricsEndpoint metrics;

    public ParityScanCommand(ParityProperties properties, ScyllaProperties scylla, DataSource dataSource,
                             ObjectProvider<CqlSession> session, MeterRegistry registry, MetricsEndpoint metrics) {
        this.properties = properties;
        this.scylla = scylla;
        this.dataSource = dataSource;
        this.session = session;
        this.registry = registry;
        this.metrics = metrics;
    }

    @Override
    public String name() {
        return "parity-scan";
    }

    @Override
    public String description() {
        return "compare every key in both stores, both directions; exit 0 only if nothing differs (the gate before a cutover step)";
    }

    @Override
    public int run() {
        metrics.start();
        CqlSession cql = session.getObject();
        ParityComparer comparer = new ParityComparer(new OldStoreReader(dataSource, properties.queryTimeoutSeconds()),
                new ScyllaEntitlementStore(cql, scylla.keyspace()));
        ParityScan scan = new ParityScan(new SourcePager(dataSource, properties.queryTimeoutSeconds()),
                new NewStoreScanner(cql, scylla.keyspace()), comparer, new RateLimiter(properties.rowsPerSecond()), properties,
                new ParityTally(registry, "parity.scan"), System::nanoTime, LockSupport::parkNanos);
        return scan.run().passed() ? OK : FAILED;
    }
}

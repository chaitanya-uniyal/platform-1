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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@code parity-scan}: the full scan ({@link ParityScan}). Exit 0 = PASS (nothing different after the recheck), 1 = FAIL.
 * The verdict is recorded in {@code parity_scan_runs} ({@link ParityScanRuns}), where the read cutover's guard looks
 * for it; a verdict that cannot be recorded exits 1.
 */
@Component
public class ParityScanCommand implements ToolkitCommand {

    private static final Logger log = LoggerFactory.getLogger(ParityScanCommand.class);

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
        ParityScan.Report report = scan.run();
        try {
            long run = new ParityScanRuns(dataSource).record(report, scylla.keyspace());
            log.info("parity-scan run {} recorded in parity_scan_runs (the read cutover's gate)", run);
        } catch (RuntimeException e) {
            // A PASS the gate cannot see is no PASS: say so, and fail, so nobody takes the exit code for the gate.
            log.error("parity-scan verdict {} could NOT be recorded in parity_scan_runs; a cutover step will not see it",
                    report.passed() ? "PASS" : "FAIL", e);
            return FAILED;
        }
        return report.passed() ? OK : FAILED;
    }
}

package com.platform1.discount.migration.parity;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.metrics.MetricsEndpoint;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.SplittableRandom;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@code parity-sample}: the continuous sampling mode ({@link ParitySampler}), with its metrics served to Prometheus.
 * Runs until SIGTERM (or {@code --parity.sample.duration}); on SIGTERM it finishes the round, rechecks the suspects
 * still waiting, prints its RESULT line and exits. Exit 0 if no mismatch was confirmed during the run, 1 otherwise.
 */
@Component
public class ParitySampleCommand implements ToolkitCommand {

    private static final Logger log = LoggerFactory.getLogger(ParitySampleCommand.class);

    private final ParityProperties properties;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;
    private final MeterRegistry registry;
    private final MetricsEndpoint metrics;

    public ParitySampleCommand(ParityProperties properties, ScyllaProperties scylla, DataSource dataSource,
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
        return "parity-sample";
    }

    @Override
    public String description() {
        return "compare random keys continuously and serve the mismatch rate to Prometheus (until SIGTERM)";
    }

    @Override
    public int run() {
        metrics.start();
        CqlSession cql = session.getObject();
        OldStoreReader old = new OldStoreReader(dataSource, properties.queryTimeoutSeconds());
        ParitySampler sampler = new ParitySampler(old, new NewStoreScanner(cql, scylla.keyspace()),
                new ParityComparer(old, new ScyllaEntitlementStore(cql, scylla.keyspace())), properties,
                new ParityTally(registry, "parity.sample"), registry, new SplittableRandom(), System::nanoTime,
                LockSupport::parkNanos);
        Duration grace = properties.recheckDelay().plusSeconds(15);
        Thread hook = new Thread(() -> {
            log.warn("SIGTERM: finishing the round and the waiting rechecks (at most {})", grace);
            sampler.requestStop();
            try {
                if (!sampler.awaitFinished(grace)) {
                    log.error("parity-sample did not finish within {}", grace);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "parity-sample-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            return sampler.run().mismatchesTotal() == 0 ? OK : FAILED;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException shuttingDown) {
                // SIGTERM: the hook is running and waits for us
            }
        }
    }
}

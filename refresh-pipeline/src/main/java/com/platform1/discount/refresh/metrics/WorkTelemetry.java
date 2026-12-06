package com.platform1.discount.refresh.metrics;

import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.worker.LeaseStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Everything the work command reports, for one run: the meters ({@link WorkMetrics}), the live endpoint, a sampler of
 * the cycle's shard counts, and the outcome push when the run ends. Reporting never stops a cycle: a failed sample or
 * push is logged and the work goes on.
 */
@Component
public class WorkTelemetry {

    private static final Logger log = LoggerFactory.getLogger(WorkTelemetry.class);
    /** The advisory-lock key of the outcome push ("refr"): one push at a time across every work process. */
    static final long OUTCOME_LOCK = 0x72656672L;

    private final MeterRegistry registry;
    private final MetricsEndpoint endpoint;
    private final OutcomePusher pusher;
    private final MetricsProperties properties;

    public WorkTelemetry(MeterRegistry registry, MetricsEndpoint endpoint, OutcomePusher pusher,
                         MetricsProperties properties) {
        this.registry = registry;
        this.endpoint = endpoint;
        this.pusher = pusher;
        this.properties = properties;
    }

    /** Starts reporting on a cycle; close the session when the workers have stopped. */
    public Session open(DataSource dataSource, LeaseStore leases, long cycleId, int workers, AdaptiveThrottle throttle) {
        return new Session(dataSource, leases, cycleId, new WorkMetrics(registry, cycleId, workers, throttle));
    }

    /** One run's reporting. */
    public final class Session implements AutoCloseable {

        private final DataSource dataSource;
        private final LeaseStore leases;
        private final long cycleId;
        private final WorkMetrics metrics;
        private final ScheduledExecutorService sampler;

        private Session(DataSource dataSource, LeaseStore leases, long cycleId, WorkMetrics metrics) {
            this.dataSource = dataSource;
            this.leases = leases;
            this.cycleId = cycleId;
            this.metrics = metrics;
            endpoint.start();
            sampler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "metrics-sampler");
                t.setDaemon(true);
                return t;
            });
            long every = properties.sampleEvery().toMillis();
            sampler.scheduleWithFixedDelay(this::sample, 0, every, TimeUnit.MILLISECONDS);
        }

        public WorkMetrics metrics() {
            return metrics;
        }

        private void sample() {
            try {
                metrics.shards(leases.progress(cycleId));
            } catch (RuntimeException e) {
                log.warn("sampling the shards of cycle {} failed: {}", cycleId, e.getMessage());
            }
        }

        /**
         * Reads the cycle's state and pushes it while holding a PostgreSQL advisory lock (sweep after I3a, row 55): two
         * processes ending together would otherwise push in either order, and the older reading could land last. Under
         * the lock each [read, push] runs after the previous one, so the last push carries the newest state. The wait
         * is bounded (lock_timeout); a push must never stop a cycle.
         */
        private void pushOutcome() {
            try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                s.execute("SET lock_timeout = '10s'");
                s.execute("SELECT pg_advisory_lock(" + OUTCOME_LOCK + ")");
                try {
                    pusher.push(CycleOutcome.read(dataSource, leases, cycleId, properties.cycleInterval()));
                } finally {
                    s.execute("SELECT pg_advisory_unlock(" + OUTCOME_LOCK + ")");
                    s.execute("RESET lock_timeout");   // the connection goes back to the pool
                }
            } catch (SQLException | RuntimeException e) {
                log.warn("pushing the outcome of cycle {} failed, nothing pushed: {}", cycleId, e.getMessage());
            }
        }

        /** A last sample, the outcome push, then the endpoint stops. */
        @Override
        public void close() {
            sampler.shutdownNow();
            sample();
            if (pusher.enabled()) {
                pushOutcome();
            }
            endpoint.close();
        }
    }
}

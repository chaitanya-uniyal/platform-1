package com.platform1.discount.migration.backfill;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.metrics.MetricsEndpoint;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@code backfill}: copies PostgreSQL entitlements to ScyllaDB (run {@code scylla-migrate} first). Resumes from its
 * checkpoint; {@code --backfill.restart=true} starts over. On SIGTERM it finishes the current page, saves the
 * checkpoint and exits (Spring's own shutdown hook is off, so the connections stay open until then).
 * Progress is also served to Prometheus while it runs ({@link MetricsEndpoint}): {@code backfill_rows_copied_total}
 * and {@code backfill_pages_total}, counted when a page's writes are acknowledged (a replayed page counts again).
 */
@Component
public class BackfillCommand implements ToolkitCommand {

    private static final Logger log = LoggerFactory.getLogger(BackfillCommand.class);
    static final Duration STOP_GRACE = Duration.ofSeconds(25);

    private final BackfillProperties properties;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;
    private final Clock clock;
    private final MetricsEndpoint metrics;
    private final Counter rowsCopied;
    private final Counter pagesCopied;

    public BackfillCommand(BackfillProperties properties, ScyllaProperties scylla, DataSource dataSource,
                           ObjectProvider<CqlSession> session, Clock clock, MeterRegistry registry, MetricsEndpoint metrics) {
        this.properties = properties;
        this.scylla = scylla;
        this.dataSource = dataSource;
        this.session = session;
        this.clock = clock;
        this.metrics = metrics;
        this.rowsCopied = Counter.builder("backfill.rows.copied").tag("job", properties.jobId())
                .description("rows written to ScyllaDB and acknowledged, this run").register(registry);
        this.pagesCopied = Counter.builder("backfill.pages").tag("job", properties.jobId())
                .description("pages written to ScyllaDB and acknowledged, this run").register(registry);
    }

    @Override
    public String name() {
        return "backfill";
    }

    @Override
    public String description() {
        return "copy PostgreSQL entitlements to ScyllaDB, resumable; --backfill.restart=true starts over";
    }

    /**
     * The SIGTERM hook: ask the job to stop after its current page, and wait until the command has REPORTED (its RESULT
     * line), not only until the job returned: the JVM exits when this hook returns, and in I2 Phase 8 one run lost the
     * race (STOPPED logged, no RESULT line). True if everything finished within {@code grace}.
     */
    static boolean stopGracefully(BackfillJob job, CountDownLatch reported, Duration grace) {
        log.warn("SIGTERM: finishing the current page, then saving the checkpoint");
        job.requestStop();
        try {
            if (job.awaitFinished(grace) && reported.await(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                return true;
            }
            log.error("backfill did not stop within {}; the last saved checkpoint still holds", grace);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    @Override
    public int run() {
        metrics.start();
        CqlSession cql = session.getObject();
        Optional<Duration> sync = CommitLogSync.period(cql);
        if (sync.isEmpty()) {
            log.warn("backfill: the store does not report its commit-log sync period (system.config); cannot check "
                    + "backfill.durability-window ({}) against it", properties.durabilityWindow());
        } else if (properties.durabilityWindow().compareTo(sync.get()) <= 0) {
            log.error("backfill.durability-window {} must be longer than the store's commit-log sync period {}: a crash "
                    + "can lose that much acknowledged work, and a resume would trust it", properties.durabilityWindow(), sync.get());
            return USAGE;
        }
        CheckpointStore checkpoints = new CheckpointStore(cql, scylla.keyspace(), clock);
        if (properties.restart()) {
            log.warn("backfill {}: --backfill.restart=true, deleting the checkpoint and copying everything again", properties.jobId());
            checkpoints.delete(properties.jobId());
        }
        BackfillJob job = new BackfillJob(new SourcePager(dataSource, properties.queryTimeoutSeconds()),
                new ScyllaEntitlementStore(cql, scylla.keyspace()), checkpoints, new RateLimiter(properties.rowsPerSecond()),
                properties.settings(), (page, rows) -> {
                    rowsCopied.increment(rows.size());
                    pagesCopied.increment();
                });
        CountDownLatch reported = new CountDownLatch(1);
        Thread hook = new Thread(() -> stopGracefully(job, reported, STOP_GRACE), "backfill-graceful-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            BackfillJob.Report r = job.run(UUID.randomUUID().toString());
            log.info("RESULT backfill job={} outcome={} rowsCopiedTotal={} pagesTotal={} rowsThisRun={} pagesThisRun={} "
                            + "pageRetries={} seconds={} rowsPerSecond={} lastKey='{}'", properties.jobId(), r.outcome(),
                    r.rowsCopiedTotal(), r.pagesTotal(), r.rowsThisRun(), r.pagesThisRun(), r.pageRetries(),
                    r.elapsed().toSeconds(), r.rowsPerSecond(), r.lastKey());
            return OK;
        } catch (BackfillRefusedException e) {
            log.error("backfill refused: {}", e.getMessage());
            return REFUSED;
        } finally {
            reported.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException shuttingDown) {
                // the JVM is already shutting down (SIGTERM): the hook is running and waits for us
            }
        }
    }
}

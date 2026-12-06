package com.platform1.discount.refresh.worker;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.metrics.WorkTelemetry;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.process.RangeProcessor;
import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.throttle.ThrottleProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code work --work.cycle-id=N --work.workers=W}: runs W workers on a planned cycle until every shard is completed.
 * Start the same command in more processes (or on more machines) to add workers; they coordinate only through the
 * leases in the database. The workers of one process share one write throttle ({@link AdaptiveThrottle}, Phase 6):
 * its cap is per process.
 */
@Component
public class WorkCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(WorkCommand.class);

    private final DataSource dataSource;
    private final WorkProperties work;
    private final ProcessProperties process;
    private final ThrottleProperties throttle;
    private final Clock clock;
    private final WorkTelemetry telemetry;

    public WorkCommand(DataSource dataSource, WorkProperties work, ProcessProperties process, ThrottleProperties throttle,
                       Clock clock, WorkTelemetry telemetry) {
        this.dataSource = dataSource;
        this.work = work;
        this.process = process;
        this.throttle = throttle;
        this.clock = clock;
        this.telemetry = telemetry;
    }

    @Override
    public String name() {
        return "work";
    }

    @Override
    public String description() {
        return "run W workers on a planned cycle; --work.cycle-id=N --work.workers=W (more processes may join)";
    }

    @Override
    public int run() {
        if (work.workers() < 1 || work.leaseTtl() == null || work.leaseTtl().isZero() || work.leaseTtl().isNegative()
                || work.pollInterval() == null || work.pollInterval().isNegative() || work.maxFailures() < 1
                || work.storeOutageWait().isNegative()) {
            log.error("work.workers and work.max-failures must be >= 1, work.lease-ttl > 0, work.poll-interval >= 0 and "
                    + "work.store-outage-wait >= 0;"
                    + " got {}", work);
            return USAGE;
        }
        // Each worker holds two connections while it processes a shard (the streaming read and the write batches) and
        // briefly a third (claim, completion). Fewer would make workers wait on the pool instead of on the store.
        if (dataSource instanceof HikariDataSource hikari && hikari.getMaximumPoolSize() < 3 * work.workers()) {
            log.error("{} workers need a pool of at least {} connections; spring.datasource.hikari.maximum-pool-size is {}",
                    work.workers(), 3 * work.workers(), hikari.getMaximumPoolSize());
            return USAGE;
        }
        // A worker waits for its batch's rows while holding its shard's lease. In the worst case every worker has a full
        // batch queued before it: workers x batch-size rows at the lowest rate. That wait must end well inside the
        // lease ttl (half of it, leaving the rest for the batch's read and write), or throttled workers lose their
        // shards to each other and redo work.
        double worstWaitSeconds = (double) work.workers() * process.batchSize() / throttle.lowestRowsPerSecond();
        if (worstWaitSeconds > work.leaseTtl().toMillis() / 2_000.0) {
            log.error("{} workers x {} rows per batch at {} rows/s can wait {} s for the throttle, more than half the "
                            + "lease ttl ({}): raise throttle.min-rows-per-second (or the fixed max), or use fewer workers, "
                            + "smaller batches or a longer work.lease-ttl", work.workers(), process.batchSize(),
                    throttle.lowestRowsPerSecond(), String.format("%.1f", worstWaitSeconds), work.leaseTtl());
            return USAGE;
        }
        if (!hasStampColumn()) {
            log.error("entitlements has no refresh_cycle_id column: discount-service owns that table; start it once "
                    + "against this database (Flyway V16), then run work again");
            return REFUSED;
        }
        // Every session of the workers ends if left idle in a transaction for a lease (Phase 7): a worker frozen inside
        // its batch cannot keep its shard (or the write-strategy row) locked past its lease.
        DataSource sessions = new SessionTimeoutDataSource(dataSource, work.leaseTtl());
        LeaseStore leases = new LeaseStore(sessions, work.leaseTtl());
        boolean cycleStarted;
        try {
            cycleStarted = leases.start(work.cycleId());
        } catch (AnotherCycleRunningException e) {
            log.error("work refused: {}", e.getMessage());
            return REFUSED;
        }
        if (!cycleStarted) {
            log.error("cycle {} is missing or already DONE (status {})", work.cycleId(),
                    leases.status(work.cycleId()).orElse("none"));
            return USAGE;
        }
        boolean dryRun = leases.dryRun(work.cycleId()).orElse(false);
        if (dryRun) {
            log.info("cycle {} is a DRY_RUN: every user is computed and compared, no entitlement is written",
                    work.cycleId());
        }
        if (work.retryFailed()) {
            log.info("retry-failed: {} FAILED shards of cycle {} back to PENDING", leases.retryFailed(work.cycleId()),
                    work.cycleId());
        }
        AdaptiveThrottle writeThrottle = new AdaptiveThrottle(throttle);
        log.info("write throttle: {} rows/s per process (adaptive {}: floor {}, cut above {} us/row)",
                throttle.maxRowsPerSecond(), throttle.adaptive(), throttle.minRowsPerSecond(), throttle.targetMicrosPerRow());
        try (WorkTelemetry.Session report = telemetry.open(sessions, leases, work.cycleId(), work.workers(), writeThrottle)) {
            return runWorkers(sessions, leases, writeThrottle, report, dryRun);
        }
    }

    /** The workers until none can do more, then the cycle's end state and the RESULT line. */
    private int runWorkers(DataSource sessions, LeaseStore leases, AdaptiveThrottle writeThrottle,
                           WorkTelemetry.Session report, boolean dryRun) {
        RangeProcessor processor = new RangeProcessor(sessions, process, clock, work.cycleId(),
                report.metrics().meter(writeThrottle), dryRun);
        String processName = processId();
        long started = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(work.workers(), r -> new Thread(r, "refresh-worker"));
        List<Future<Worker.Report>> futures = new ArrayList<>();
        for (int i = 1; i <= work.workers(); i++) {
            futures.add(pool.submit(new Worker(processName + ":w" + i, work.cycleId(), leases, processor, work.pollInterval(),
                    work.maxFailures(), report.metrics(), work.storeOutageWait())));
        }
        List<Worker.Report> reports = new ArrayList<>();
        try {
            for (Future<Worker.Report> f : futures) {
                reports.add(f.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
            return FAILED;
        } catch (ExecutionException e) {
            throw new IllegalStateException("a worker failed: " + e.getCause().getMessage(), e.getCause());
        } finally {
            pool.shutdown();
        }
        long millis = (System.nanoTime() - started) / 1_000_000;
        for (Worker.Report r : reports) {
            log.info("worker {}: {} shards, {} users, {} leases lost, stopped: {}", r.owner(), r.completed(), r.users(),
                    r.leasesLost(), r.stoppedBy());
        }
        boolean done = leases.finish(work.cycleId());
        LeaseStore.Progress p = leases.progress(work.cycleId());
        for (LeaseStore.FailedShard f : leases.failedShards(work.cycleId())) {
            log.error("shard {} is FAILED after {} failures: {} (fix the cause, then work --work.retry-failed=true)",
                    f.shardNo(), f.failures(), f.lastError());
        }
        AdaptiveThrottle.Summary t = writeThrottle.summary();
        log.info("RESULT work cycle_id={} mode={} workers={} shards_by_this_process={} users_by_this_process={} "
                        + "leases_lost={} wall_ms={} cycle_done={} cycle_completed={}/{} failed_shards={} "
                        + "throttle_max={} throttle_final={} throttle_lowest={} throttle_cuts={} throttle_wait_ms={} "
                        + "rows_written={} cycle_changed_rows={}",
                work.cycleId(), dryRun ? "DRY_RUN" : "WRITE", work.workers(), reports.stream().mapToInt(Worker.Report::completed).sum(),
                reports.stream().mapToLong(Worker.Report::users).sum(),
                reports.stream().mapToInt(Worker.Report::leasesLost).sum(), millis, done, p.completed(), p.total(),
                p.failed(), throttle.maxRowsPerSecond(), t.finalRowsPerSecond(), t.lowestRowsPerSecond(), t.decreases(),
                t.waitedNanos() / 1_000_000, (long) report.metrics().rowsWritten(), leases.changedRows(work.cycleId()));
        boolean refused = reports.stream().anyMatch(r -> r.stoppedBy().startsWith("refused"));
        return done ? OK : refused ? REFUSED : FAILED;
    }

    /** discount-service's Flyway V16 (the stamp column) has run against this database. */
    private boolean hasStampColumn() {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'entitlements' "
                        + "AND column_name = 'refresh_cycle_id'"); ResultSet rs = s.executeQuery()) {
            return rs.next();
        } catch (SQLException e) {
            throw new IllegalStateException("checking the entitlements schema failed: " + e.getMessage(), e);
        }
    }

    /** host:pid, so workers of different processes and machines have different lease owners. */
    static String processId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "unknown-host";
        }
        return host + ":" + ManagementFactory.getRuntimeMXBean().getPid();
    }
}

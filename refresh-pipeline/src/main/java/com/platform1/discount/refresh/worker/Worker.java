package com.platform1.discount.refresh.worker;

import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import com.platform1.discount.refresh.process.RefreshRefusedException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * One worker: claim a shard, process it (every write batch renews the lease first), complete it, repeat. When nothing
 * is claimable it waits while other workers hold the remaining shards (one of them may die: its lease then expires and
 * this worker takes the shard over) and stops when every shard is completed.
 *
 * <ul>
 *   <li>Lease lost mid-shard (it was too slow): its uncommitted batch rolled back; it drops the shard (the new owner
 *       redoes it, the writes are idempotent) and claims another.</li>
 *   <li>Write strategy no longer OLD_ONLY: it gives the lease back and stops; so will every other worker.</li>
 *   <li>Anything else: it gives the lease back (another worker retries the shard at once) and stops, so a broken
 *       worker does not keep failing shards. Bounded retries and a "failed" state come with the checkpoint table
 *       (Phase 4).</li>
 * </ul>
 */
public final class Worker implements Callable<Worker.Report> {

    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    /** What one worker did. */
    public record Report(String owner, int completed, int leasesLost, long users, long orders, String stoppedBy) {
    }

    private final String owner;
    private final long cycleId;
    private final LeaseStore leases;
    private final RangeWork work;
    private final Duration pollInterval;

    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval) {
        this.owner = owner;
        this.cycleId = cycleId;
        this.leases = leases;
        this.work = work;
        this.pollInterval = pollInterval;
    }

    @Override
    public Report call() throws InterruptedException {
        MDC.put("worker", owner);
        int completed = 0;
        int lost = 0;
        long users = 0;
        long orders = 0;
        try {
            while (true) {
                Optional<ShardLease> claimed = leases.claim(cycleId, owner);
                if (claimed.isEmpty()) {
                    if (leases.progress(cycleId).done()) {
                        return new Report(owner, completed, lost, users, orders, "all shards completed");
                    }
                    Thread.sleep(pollInterval.toMillis());   // others hold the rest; wait for them or for an expiry
                    continue;
                }
                ShardLease lease = claimed.get();
                try {
                    RangeResult r = work.process(lease.startKey(), lease.endKey(), c -> leases.renew(c, lease));
                    if (leases.complete(lease, r.totalNanos() / 1_000_000, r.users(), r.orders())) {
                        completed++;
                        users += r.users();
                        orders += r.orders();
                        log.debug("shard {} done: {} users in {} ms", lease.shardNo(), r.users(), r.totalNanos() / 1_000_000);
                    } else {
                        lost++;
                        log.warn("shard {} processed but the lease was lost before completion (epoch {}); "
                                + "its new owner completes it", lease.shardNo(), lease.epoch());
                    }
                } catch (LeaseLostException e) {
                    lost++;
                    log.warn("shard {} dropped: {}", lease.shardNo(), e.getMessage());
                } catch (RefreshRefusedException e) {
                    leases.release(lease);
                    log.error("stopping: {}", e.getMessage());
                    return new Report(owner, completed, lost, users, orders, "refused: " + e.getMessage());
                } catch (RuntimeException e) {
                    leases.release(lease);
                    log.error("stopping after a failure on shard {} (lease released for another worker)", lease.shardNo(), e);
                    return new Report(owner, completed, lost, users, orders, "failed: " + e.getMessage());
                }
            }
        } finally {
            MDC.remove("worker");
        }
    }
}

package com.platform1.discount.refresh.worker;

import com.platform1.discount.refresh.process.BatchGuard;
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import com.platform1.discount.refresh.process.RefreshRefusedException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * One worker: claim a shard, process it from its checkpoint (every write batch renews the lease and moves the
 * checkpoint first), complete it, repeat. When nothing is claimable it waits while other workers hold the remaining
 * shards (one of them may die: its lease then expires and this worker takes the shard over, from the checkpoint) and
 * stops when no shard is left that it could ever take: all DONE, or the rest FAILED.
 *
 * <ul>
 *   <li>Lease lost mid-shard (it was too slow): its uncommitted batch rolled back; it drops the shard (the new owner
 *       continues from the checkpoint) and claims another.</li>
 *   <li>Write strategy no longer OLD_ONLY: it releases the lease (not a failure of the shard) and stops; so will every
 *       other worker.</li>
 *   <li>Anything else: the attempt is recorded as a failure of the shard (PENDING again, or FAILED after
 *       {@code maxFailures}), and this worker stops, so a broken worker does not keep failing shards. Unless the lease
 *       was already gone: then the error is the consequence of losing it (a worker frozen inside its batch had its
 *       session ended by the server's idle-in-transaction timeout, I3a Phase 7), not a fault of the shard; it counts
 *       as a lost lease and the worker goes on.</li>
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
    private final int maxFailures;
    private final WorkerEvents events;

    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval, int maxFailures) {
        this(owner, cycleId, leases, work, pollInterval, maxFailures, WorkerEvents.NONE);
    }

    /** @param events told about every completed shard, lost lease and failure (the work command's metrics) */
    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval, int maxFailures,
                  WorkerEvents events) {
        this.owner = owner;
        this.cycleId = cycleId;
        this.leases = leases;
        this.work = work;
        this.pollInterval = pollInterval;
        this.maxFailures = maxFailures;
        this.events = events;
    }

    /**
     * The poll interval spread over [0.5, 1.5) of itself (sweep after I3a, row 46): idle workers that started together
     * would otherwise ask the database in step, every interval, for as long as the last shards run.
     */
    static long jittered(Duration interval) {
        long ms = interval.toMillis();
        return ms <= 1 ? ms : ms / 2 + ThreadLocalRandom.current().nextLong(ms);
    }

    /** Every batch renews the lease, moves the checkpoint and adds its changed rows, in the batch's transaction. */
    private BatchGuard guard(ShardLease lease) {
        return new BatchGuard() {
            @Override
            public void check(Connection c, String lastKey) throws SQLException {
                leases.renew(c, lease, lastKey);
            }

            @Override
            public void check(Connection c, String lastKey, long changedRows) throws SQLException {
                leases.renew(c, lease, lastKey, changedRows);
            }
        };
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
                    LeaseStore.Progress p = leases.progress(cycleId);
                    if (p.claimable() == 0 && p.leased() == 0) {   // nothing left that anyone could take
                        return new Report(owner, completed, lost, users, orders,
                                p.done() ? "all shards completed" : "only FAILED shards left");
                    }
                    if (p.claimable() == 0) {
                        Thread.sleep(jittered(pollInterval));   // others hold the rest; wait for them or an expiry
                    }
                    continue;
                }
                ShardLease lease = claimed.get();
                if (lease.lastKey() != null) {
                    log.info("shard {} resumes after its checkpoint {} (attempt by epoch {})", lease.shardNo(),
                            lease.lastKey(), lease.epoch());
                }
                try {
                    RangeResult r = work.process(lease.startKey(), lease.lastKey(), lease.endKey(), guard(lease));
                    if (leases.complete(lease, r.totalNanos() / 1_000_000, r.users(), r.orders())) {
                        completed++;
                        events.shardCompleted(r);
                        users += r.users();
                        orders += r.orders();
                        log.debug("shard {} done: {} users in {} ms", lease.shardNo(), r.users(), r.totalNanos() / 1_000_000);
                    } else {
                        lost++;
                        events.leaseLost();
                        log.warn("shard {} processed but the lease was lost before completion (epoch {}); "
                                + "its new owner completes it", lease.shardNo(), lease.epoch());
                    }
                } catch (LeaseLostException e) {
                    lost++;
                    events.leaseLost();
                    log.warn("shard {} dropped: {}", lease.shardNo(), e.getMessage());
                } catch (RefreshRefusedException e) {
                    leases.release(lease);
                    log.error("stopping: {}", e.getMessage());
                    return new Report(owner, completed, lost, users, orders, "refused: " + e.getMessage());
                } catch (RuntimeException e) {
                    Optional<String> state = leases.fail(lease, String.valueOf(e.getMessage()), maxFailures);
                    if (state.isEmpty()) {
                        lost++;
                        events.leaseLost();
                        log.warn("shard {} dropped: its lease was gone when it failed ({})", lease.shardNo(),
                                e.getMessage());
                        continue;
                    }
                    events.shardFailed(state.get());
                    log.error("stopping after a failure on shard {} (now {})", lease.shardNo(), state.get(), e);
                    return new Report(owner, completed, lost, users, orders, "failed: " + e.getMessage());
                }
            }
        } finally {
            MDC.remove("worker");
        }
    }
}

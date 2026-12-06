package com.platform1.discount.refresh.worker;

import com.platform1.discount.refresh.process.BatchGuard;
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import com.platform1.discount.refresh.process.RefreshRefusedException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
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
    private final Duration storeOutageWait;
    private long outageStart = -1;   // System.nanoTime() of the first failed store call in a row; -1 = none
    /** Store-unavailable errors per shard, in a row: a shard that keeps breaking its connection is the shard's fault. */
    private final Map<Integer, Integer> outageStrikes = new HashMap<>();
    static final int OUTAGE_STRIKES = 3;

    /** The default {@code work.store-outage-wait}. */
    public static final Duration DEFAULT_STORE_OUTAGE_WAIT = Duration.ofMinutes(2);

    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval, int maxFailures) {
        this(owner, cycleId, leases, work, pollInterval, maxFailures, WorkerEvents.NONE);
    }

    /** @param events told about every completed shard, lost lease and failure (the work command's metrics) */
    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval, int maxFailures,
                  WorkerEvents events) {
        this(owner, cycleId, leases, work, pollInterval, maxFailures, events, DEFAULT_STORE_OUTAGE_WAIT);
    }

    /**
     * @param storeOutageWait how long the worker waits out an unavailable store (a restart, a failover) before it
     *                        gives up; meanwhile it records nothing against any shard
     */
    public Worker(String owner, long cycleId, LeaseStore leases, RangeWork work, Duration pollInterval, int maxFailures,
                  WorkerEvents events, Duration storeOutageWait) {
        this.owner = owner;
        this.cycleId = cycleId;
        this.leases = leases;
        this.work = work;
        this.pollInterval = pollInterval;
        this.maxFailures = maxFailures;
        this.events = events;
        this.storeOutageWait = storeOutageWait;
    }

    /**
     * The store, not the shard, is the problem (sweep after I3a, row 52: a PostgreSQL restart mid-cycle made every
     * worker record a failure against its innocent shard and stop): a connection error (SQLSTATE class 08) or the
     * server shutting down or not yet accepting connections (57P01-57P03), anywhere in the cause chain.
     */
    static boolean storeUnavailable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null
                    && (s.getSQLState().startsWith("08") || s.getSQLState().matches("57P0[123]"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Waits out an unavailable store: nothing is recorded (a lease it held simply expires, and a checkpoint is never
     * ahead of the committed work), then the loop asks again.
     *
     * @return false once the store has been unavailable for {@code storeOutageWait} (at once if that is zero)
     * @throws RuntimeException {@code e} itself when it is not a store outage
     */
    private boolean waitOutStore(RuntimeException e) throws InterruptedException {
        if (!storeUnavailable(e)) {
            throw e;
        }
        long now = System.nanoTime();
        if (outageStart < 0) {
            outageStart = now;
            events.storeOutage();
            log.warn("the store is unavailable ({}); waiting up to {} for it, recording nothing", e.getMessage(),
                    storeOutageWait);
        }
        if (now - outageStart >= storeOutageWait.toNanos()) {   // 0s: do not wait at all
            return false;
        }
        Thread.sleep(Math.max(200, jittered(pollInterval)));
        return true;
    }

    /**
     * The poll interval spread over [0.5, 1.5) of itself (sweep after I3a, row 46): idle workers that started together
     * would otherwise ask the database in step, every interval, for as long as the last shards run.
     */
    static long jittered(Duration interval) {
        long ms = interval.toMillis();
        return ms <= 1 ? ms : ms / 2 + ThreadLocalRandom.current().nextLong(ms);
    }

    private Report outageReport(int completed, int lost, long users, long orders) {
        return new Report(owner, completed, lost, users, orders,
                "failed: the store was unavailable for longer than " + storeOutageWait);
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
                Optional<ShardLease> claimed;
                LeaseStore.Progress p = null;
                try {
                    claimed = leases.claim(cycleId, owner);
                    if (claimed.isEmpty()) {
                        p = leases.progress(cycleId);
                    }
                } catch (RuntimeException e) {
                    if (!waitOutStore(e)) {
                        return outageReport(completed, lost, users, orders);
                    }
                    continue;
                }
                if (outageStart >= 0) {
                    log.info("the store is back after {} ms", (System.nanoTime() - outageStart) / 1_000_000);
                    outageStart = -1;
                }
                if (claimed.isEmpty()) {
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
                        outageStrikes.remove(lease.shardNo());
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
                    // A restart breaks the connections of every shard in flight once; a shard that breaks its
                    // connection OUTAGE_STRIKES times in a row while claims keep working is failing on its own.
                    if (storeUnavailable(e) && outageStrikes.merge(lease.shardNo(), 1, Integer::sum) < OUTAGE_STRIKES) {
                        if (!waitOutStore(e)) {
                            return outageReport(completed, lost, users, orders);
                        }
                        continue;
                    }
                    Optional<String> state;
                    try {
                        state = leases.fail(lease, String.valueOf(e.getMessage()), maxFailures);
                    } catch (RuntimeException failing) {
                        if (!waitOutStore(failing)) {
                            return outageReport(completed, lost, users, orders);
                        }
                        continue;
                    }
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

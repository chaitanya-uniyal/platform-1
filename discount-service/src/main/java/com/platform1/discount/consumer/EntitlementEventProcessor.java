package com.platform1.discount.consumer;

import com.platform1.discount.dualwrite.DualWriteEntitlementRepository;
import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.dualwrite.WriteStrategySwitch;
import com.platform1.discount.cache.CachingEntitlementReader;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.KnownUsers;
import com.platform1.discount.entitlement.OrderStateChange;
import java.time.Clock;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * One database transaction per event:
 * <ol>
 *   <li>check the user is known (else throw: retry later),</li>
 *   <li>insert the event ID into processed_events: a conflict means we have seen it, so skip,</li>
 *   <li>apply the change only if its version is newer,</li>
 *   <li>commit. Only then is the cache entry deleted and (by the container, after this method returns)
 *       the Kafka offset committed.</li>
 * </ol>
 * Effects are exactly-once even though Kafka delivery is at-least-once: duplicates are stopped by the
 * event ID and by the version guard. The dedupe insert and the update share a transaction, so a crash
 * between them cannot record "processed" without the update (or the reverse).
 */
@Service
public class EntitlementEventProcessor {

    private final KnownUsers knownUsers;
    private final DualWriteEntitlementRepository entitlements;
    private final WriteStrategySwitch strategy;
    private final CachingEntitlementReader cache;
    private final JdbcClient jdbc;
    private final Clock clock;

    public EntitlementEventProcessor(
            KnownUsers knownUsers, DualWriteEntitlementRepository entitlements, WriteStrategySwitch strategy,
            CachingEntitlementReader cache, JdbcClient jdbc, Clock clock) {
        this.knownUsers = knownUsers;
        this.entitlements = entitlements;
        this.strategy = strategy;
        this.cache = cache;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public ProcessResult process(OrderStateChange change) {
        if (!knownUsers.exists(change.userId())) {
            throw new UserNotYetKnownException(change.userId()); // rolls back; nothing recorded
        }
        int inserted = jdbc.sql("INSERT INTO processed_events (event_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", change.eventId())
                .update();
        if (inserted == 0) {
            return ProcessResult.DUPLICATE;
        }

        WriteStrategy writes = strategy.current();   // once per event: a switch never splits one event
        Instant now = clock.instant();
        Entitlement current = entitlements.find(change.userId(), writes)
                .orElseGet(() -> Entitlement.initial(change.userId(), now));
        var next = current.apply(change, now);
        if (next.isEmpty()) {
            // Stale against the source of truth. Under DUAL_NEW_PRIMARY this can be the retry of a half-succeeded
            // attempt (ScyllaDB written, PostgreSQL rolled back): make PostgreSQL catch up (I2 Phase 8, drill 2).
            if (entitlements.catchUpOld(current, writes)) {
                invalidateAfterCommit(change.userId(), current.version());
            }
            return ProcessResult.STALE;
        }
        // The SQL also guards "version < new", so even a racing consumer cannot move the version backwards.
        if (!entitlements.write(next.get(), writes)) {
            return ProcessResult.STALE;
        }
        invalidateAfterCommit(change.userId(), next.get().version());
        return ProcessResult.APPLIED;
    }

    /**
     * Evicting before commit would let a concurrent reader re-cache the OLD row between the eviction and
     * the commit. Evicting after commit leaves only the (TTL-bounded) window where Redis is briefly stale.
     */
    private void invalidateAfterCommit(String userId, long version) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.invalidate(userId, version);   // a fence: an older fill cannot land after it
            }
        });
    }
}

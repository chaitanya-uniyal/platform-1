package com.platform1.discount.budget;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spends a discount exactly once per idempotency key.
 *
 * <p>Flow: (1) if the key already has a redemption, return it (replay) or report a conflict if the payload
 * differs; (2) otherwise reserve budget and insert the redemption in one transaction. Two concurrent requests
 * with the same key can both pass step 1. Then the UNIQUE constraint on {@code idempotency_key} lets exactly one
 * insert win. The loser's transaction rolls back (with the SQL ledger, that also undoes its spend), or its Redis
 * reservation is released. It then returns the winner's row. Retry logic alone cannot give this guarantee; the
 * constraint is the safety net.
 */
public class RedemptionService {

    private static final Logger log = LoggerFactory.getLogger(RedemptionService.class);

    private final BudgetLedger ledger;
    private final RedemptionRepository redemptions;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;
    private final Timer latency;

    public RedemptionService(BudgetLedger ledger, RedemptionRepository redemptions, TransactionTemplate tx,
                             MeterRegistry metrics) {
        this.ledger = ledger;
        this.redemptions = redemptions;
        this.tx = tx;
        this.metrics = metrics;
        this.latency = Timer.builder("redemption.latency").tag("ledger", ledger.name())
                .publishPercentileHistogram().register(metrics);
    }

    public RedemptionOutcome redeem(RedeemCommand raw) {
        return latency.record(() -> {
            RedemptionOutcome outcome = doRedeem(normalize(raw));
            metrics.counter("redemptions", "ledger", ledger.name(), "outcome",
                    outcome.getClass().getSimpleName().toLowerCase()).increment();
            return outcome;
        });
    }

    public String ledgerName() {
        return ledger.name();
    }

    private RedemptionOutcome doRedeem(RedeemCommand cmd) {
        var existing = redemptions.findByIdempotencyKey(cmd.idempotencyKey());
        if (existing.isPresent()) {
            return resolve(existing.get(), cmd);
        }
        AtomicBoolean reserved = new AtomicBoolean();
        try {
            Redemption created = tx.execute(status -> {
                ledger.reserve(cmd.campaignId(), cmd.userId(), cmd.amount());
                reserved.set(true);
                return redemptions.insert(cmd);
            });
            return new RedemptionOutcome.Created(created);
        } catch (BudgetRejectedException e) {
            return new RedemptionOutcome.Rejected(e.reason());
        } catch (DuplicateKeyException e) {
            // Lost the race for this key. SQL ledger: the rollback already undid our spend. Redis: give it back.
            compensate(cmd, reserved);
            return redemptions.findByIdempotencyKey(cmd.idempotencyKey())
                    .map(winner -> resolve(winner, cmd))
                    .orElseThrow(() -> e); // cannot happen: the key exists, that is why we failed
        } catch (RuntimeException e) {
            compensate(cmd, reserved);
            throw e;
        }
    }

    private RedemptionOutcome resolve(Redemption existing, RedeemCommand cmd) {
        return existing.sameRequestAs(cmd)
                ? new RedemptionOutcome.Replayed(existing)
                : new RedemptionOutcome.KeyConflict(existing);
    }

    private void compensate(RedeemCommand cmd, AtomicBoolean reserved) {
        if (reserved.get() && !ledger.transactional()) {
            try {
                ledger.release(cmd.campaignId(), cmd.userId(), cmd.amount());
            } catch (RuntimeException releaseFailure) {
                // Budget stays reserved but unrecorded: a leak in the safe direction, repaired when the campaign is
                // reloaded from redemptions. Counted so it is visible.
                metrics.counter("budget.release.failures", "ledger", ledger.name()).increment();
                log.error("Failed to release reservation campaign={} user={}", cmd.campaignId(), cmd.userId(),
                        releaseFailure);
            }
        }
    }

    private static RedeemCommand normalize(RedeemCommand c) {
        return new RedeemCommand(c.idempotencyKey(), c.userId(), c.campaignId(), Money.requirePositiveCents(c.amount()));
    }
}

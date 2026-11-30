package com.platform1.discount.budget;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spends a discount exactly once per idempotency key.
 *
 * <p>Flow: (1) if the key already has a redemption, return it (replay) or report a conflict if the payload
 * differs; (2) otherwise, in one transaction, INSERT the redemption (claiming the key) and then reserve budget.
 * Two concurrent requests with the same key can both pass step 1. The UNIQUE constraint on
 * {@code idempotency_key} then makes the second insert wait for the first transaction and fail if it commits, so
 * the loser never touches the budget and replays the winner. Retry logic alone cannot give this guarantee; the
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
        try {
            ledger.prepare(cmd.campaignId()); // outside the transaction on purpose (see BudgetLedger.prepare)
        } catch (BudgetRejectedException e) {
            return new RedemptionOutcome.Rejected(e.reason());
        }
        AtomicBoolean reserved = new AtomicBoolean();
        AtomicLong token = new AtomicLong();
        try {
            Redemption created = tx.execute(status -> {
                // Claim the key FIRST. A concurrent twin with the same key now blocks on the unique index until
                // this transaction ends: if we commit, the twin gets DuplicateKeyException and replays our result;
                // if we are rejected and roll back, the twin is evaluated on its own. Reserving first (the original
                // order) let a twin be checked against its own winner's spend and wrongly come back Rejected.
                Redemption row = redemptions.insert(cmd);
                token.set(ledger.reserve(cmd.campaignId(), cmd.userId(), cmd.amount(), cmd.idempotencyKey()));
                reserved.set(true);
                return row;
            });
            return new RedemptionOutcome.Created(created);
        } catch (BudgetRejectedException e) {
            return new RedemptionOutcome.Rejected(e.reason()); // the claimed row rolled back with the transaction
        } catch (DuplicateKeyException e) {
            compensate(cmd, reserved, token);
            return redemptions.findByIdempotencyKey(cmd.idempotencyKey())
                    .map(winner -> resolve(winner, cmd))
                    .orElseThrow(() -> e); // cannot happen: the key exists, that is why we failed
        } catch (DataIntegrityViolationException e) {
            compensate(cmd, reserved, token);
            if (isForeignKeyViolation(e)) {
                return new RedemptionOutcome.Rejected(RejectionReason.CAMPAIGN_NOT_FOUND); // insert runs before the ledger now
            }
            throw e;
        } catch (RuntimeException e) {
            compensate(cmd, reserved, token);
            throw e;
        }
    }

    private static boolean isForeignKeyViolation(DataIntegrityViolationException e) {
        return NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql
                && "23503".equals(sql.getSQLState());
    }

    private RedemptionOutcome resolve(Redemption existing, RedeemCommand cmd) {
        return existing.sameRequestAs(cmd)
                ? new RedemptionOutcome.Replayed(existing)
                : new RedemptionOutcome.KeyConflict(existing);
    }

    private void compensate(RedeemCommand cmd, AtomicBoolean reserved, AtomicLong token) {
        if (reserved.get() && !ledger.transactional()) {
            try {
                ledger.release(cmd.campaignId(), cmd.userId(), cmd.amount(), token.get(), cmd.idempotencyKey());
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

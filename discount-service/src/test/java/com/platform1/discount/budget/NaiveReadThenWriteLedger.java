package com.platform1.discount.budget;

import java.math.BigDecimal;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * DELIBERATELY BROKEN (test sources only). The classic read-modify-write race:
 * read the remaining budget, check it in Java, then write back an absolute value. Two threads that both
 * read "1.00" both pass the check and both write "0.00": two spends, one decrement (a lost update).
 * The CHECK (budget_remaining >= 0) constraint cannot catch it, because every value written is >= 0.
 * Each statement auto-commits (no transaction), which is how this bug usually appears in real code.
 */
final class NaiveReadThenWriteLedger implements BudgetLedger {

    private final JdbcClient jdbc;

    NaiveReadThenWriteLedger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String name() {
        return "naive";
    }

    @Override
    public long reserve(String campaignId, String userId, BigDecimal amount, String reservationId) {
        BigDecimal remaining = jdbc.sql("SELECT budget_remaining FROM campaigns WHERE campaign_id = :id")
                .param("id", campaignId).query(BigDecimal.class).single();
        if (remaining.compareTo(amount) < 0) {
            throw new BudgetRejectedException(RejectionReason.INSUFFICIENT_BUDGET);
        }
        jdbc.sql("UPDATE campaigns SET budget_remaining = :v WHERE campaign_id = :id")
                .param("v", remaining.subtract(amount)).param("id", campaignId).update();
        return 0;
    }

    @Override
    public BigDecimal remaining(String campaignId) {
        return jdbc.sql("SELECT budget_remaining FROM campaigns WHERE campaign_id = :id").param("id", campaignId)
                .query(BigDecimal.class).single();
    }

    @Override
    public void release(String campaignId, String userId, BigDecimal amount, long token, String reservationId) {
        throw new UnsupportedOperationException("naive ledger is for the race demonstration only");
    }
}

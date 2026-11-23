package com.platform1.discount.budget;

/**
 * Thrown (rather than returned) so the enclosing transaction rolls back automatically: a rejection
 * after a partial update (for example, the user-cap row was incremented but the campaign budget
 * was short) must leave no trace. Callers map it to a normal "rejected" result outside the transaction.
 */
public class BudgetRejectedException extends RuntimeException {

    private final RejectionReason reason;

    public BudgetRejectedException(RejectionReason reason) {
        super(reason.name(), null, false, false); // no stack trace: this is a business outcome, not a bug
        this.reason = reason;
    }

    public RejectionReason reason() {
        return reason;
    }
}

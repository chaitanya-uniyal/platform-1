package com.platform1.discount.budget;

/** Why a spend was refused. None of these are errors: they are normal business outcomes. */
public enum RejectionReason {
    CAMPAIGN_NOT_FOUND,
    CAMPAIGN_NOT_ACTIVE,
    USER_CAP_EXCEEDED,
    INSUFFICIENT_BUDGET,
    /** The Redis ledger cannot be trusted right now (for example, Redis may evict budget keys): nothing was spent. */
    LEDGER_UNAVAILABLE
}

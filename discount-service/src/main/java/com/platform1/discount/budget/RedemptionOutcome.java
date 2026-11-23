package com.platform1.discount.budget;

/** Every way a redemption request can end. None is an exception: all are normal results for the caller. */
public sealed interface RedemptionOutcome {

    /** A new spend was recorded. */
    record Created(Redemption redemption) implements RedemptionOutcome {}

    /** A retry of an earlier successful request: the original result, nothing spent again. */
    record Replayed(Redemption redemption) implements RedemptionOutcome {}

    /** The key was already used for a DIFFERENT request. Almost always a client bug. */
    record KeyConflict(Redemption existing) implements RedemptionOutcome {}

    /** Refused by the budget rules. Not stored, so a later retry with the same key is evaluated again. */
    record Rejected(RejectionReason reason) implements RedemptionOutcome {}
}

package com.platform1.discount.consumer;

public enum ProcessResult {
    APPLIED,
    /** Same event ID seen before: redelivery after a crash or rebalance. Harmless. */
    DUPLICATE,
    /** Event is older than the stored version: arrived out of order. Harmless. */
    STALE
}

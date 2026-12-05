package com.platform1.discount.refresh.worker;

/** A cycle cannot start while another one is RUNNING (one running cycle at a time, refresh V5). */
public class AnotherCycleRunningException extends RuntimeException {

    public AnotherCycleRunningException(long cycleId) {
        super("cycle " + cycleId + " cannot start: another cycle is RUNNING (one at a time); finish that one first");
    }
}

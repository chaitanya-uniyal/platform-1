package com.platform1.discount.refresh.oldjob;

/** The old job did not start, or stopped, because writing would be unsafe. Batches already committed stay committed. */
public class OldJobRefusedException extends RuntimeException {

    public OldJobRefusedException(String message) {
        super(message);
    }
}

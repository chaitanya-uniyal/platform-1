package com.platform1.discount.refresh.process;

/** Processing did not start, or stopped, because writing would be unsafe. Batches already committed stay committed. */
public class RefreshRefusedException extends RuntimeException {

    public RefreshRefusedException(String message) {
        super(message);
    }
}

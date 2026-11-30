package com.platform1.discount.dualwrite;

/**
 * ScyllaDB is required (it is the source of truth) but not reachable. Thrown inside the event's transaction, so nothing
 * is recorded and the event goes to the retry topic.
 */
public class NewStoreUnavailableException extends RuntimeException {

    public NewStoreUnavailableException(String message) {
        super(message);
    }
}

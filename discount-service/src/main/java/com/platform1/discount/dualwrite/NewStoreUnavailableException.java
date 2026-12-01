package com.platform1.discount.dualwrite;

/**
 * ScyllaDB is required but not reachable. On the write path (it is the source of truth) it is thrown inside the
 * event's transaction, so nothing is recorded and the event goes to the retry topic. On the read path (NEW_ONLY, where
 * PostgreSQL is no longer written) the API answers 503.
 */
public class NewStoreUnavailableException extends RuntimeException {

    public NewStoreUnavailableException(String message) {
        super(message);
    }

    public NewStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}

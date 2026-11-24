package com.platform1.discount.legacy;

/** The order service could not answer (timeout, connection refused, 5xx). Mapped to HTTP 503 for the caller. */
public class LegacyLookupException extends RuntimeException {
    public LegacyLookupException(String message, Throwable cause) {
        super(message, cause);
    }
}

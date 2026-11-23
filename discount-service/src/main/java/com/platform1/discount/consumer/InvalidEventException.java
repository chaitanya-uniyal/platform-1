package com.platform1.discount.consumer;

/** Malformed or invalid payload. Retrying cannot fix it, so it goes straight to the dead-letter topic. */
public class InvalidEventException extends RuntimeException {
    public InvalidEventException(String message, Throwable cause) {
        super(message, cause);
    }
}

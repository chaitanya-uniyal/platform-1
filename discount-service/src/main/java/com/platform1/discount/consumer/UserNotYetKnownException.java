package com.platform1.discount.consumer;

/** Retryable: the user's registration may simply not have been processed yet. */
public class UserNotYetKnownException extends RuntimeException {
    public UserNotYetKnownException(String userId) {
        super("user not yet known: " + userId);
    }
}

package com.platform1.discount.migration.seed;

/** The seed did not start because doing so would be unsafe or impossible; nothing was changed. */
public class SeedRefusedException extends RuntimeException {

    public SeedRefusedException(String message) {
        super(message);
    }
}

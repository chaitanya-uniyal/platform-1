package com.platform1.discount.migration.backfill;

/** Another run owns the job (or claimed it at the same moment); this run stops without writing progress. */
public class BackfillRefusedException extends RuntimeException {

    public BackfillRefusedException(String message) {
        super(message);
    }
}

package com.platform1.discount.migration.decommission;

/** A decommission step whose precondition does not hold (the toolkit's check or a V14 guard); nothing changed. */
public class DecommissionRefusedException extends RuntimeException {

    public DecommissionRefusedException(String message) {
        super(message);
    }
}

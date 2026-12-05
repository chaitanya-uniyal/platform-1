package com.platform1.discount.refresh.orders;

/** The order-history seed did not start because doing so would be unsafe or wrong; nothing was changed. */
public class OrderSeedRefusedException extends RuntimeException {

    public OrderSeedRefusedException(String message) {
        super(message);
    }
}

package com.platform1.discount.entitlement;

/**
 * The single place that says which orders "count" towards losing first-order eligibility.
 * See ADR 0001. Scope is "first order on this platform", keyed by user_id.
 *
 * <ul>
 *   <li>PLACED counts: the discount is consumed at placement.</li>
 *   <li>CANCELLED does not: the user never received the goods, so they may still be "first-time".</li>
 *   <li>REFUNDED counts: if it did not, buy-refund-rebuy would farm the discount repeatedly (the
 *       fraud pattern in Initiative 4).</li>
 *   <li>A guest order does not count until it is linked to an account: there is no user_id to key on,
 *       and linking later emits a fresh state change. Cost: a guest can create an account afterwards
 *       and still look new. We accept that; fraud rules (Initiative 4) address it.</li>
 * </ul>
 */
public final class FirstOrderPolicy {

    private FirstOrderPolicy() {}

    public static boolean counts(OrderStatus status, boolean linkedToAccount) {
        if (!linkedToAccount) {
            return false;
        }
        return switch (status) {
            case PLACED, REFUNDED -> true;
            case CANCELLED -> false;
        };
    }
}

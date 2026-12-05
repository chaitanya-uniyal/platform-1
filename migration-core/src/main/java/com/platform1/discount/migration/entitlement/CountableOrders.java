package com.platform1.discount.migration.entitlement;

import java.util.Set;

/**
 * Which orders "count" towards losing first-order eligibility and towards the repeat tier (ADR 0001), in ONE place for
 * discount-service ({@code FirstOrderPolicy}) and the Initiative 3a refresh pipeline, which recomputes every user's
 * entitlement from the order history and must reach the same answer as the event path.
 *
 * <ul>
 *   <li>PLACED counts: the discount is consumed at placement.</li>
 *   <li>CANCELLED does not: the user never received the goods.</li>
 *   <li>REFUNDED counts: otherwise buy-refund-rebuy would farm the first-order discount.</li>
 *   <li>A guest order counts only once it is linked to an account (there is no user to key it on before).</li>
 * </ul>
 * Statuses are names (as stored), like {@link RepeatTiers}, so this library needs no copy of the service's enum.
 */
public final class CountableOrders {

    /** Every order status the platform knows, as stored. */
    public static final Set<String> STATUSES = Set.of("PLACED", "CANCELLED", "REFUNDED");

    private CountableOrders() {
    }

    /**
     * @throws IllegalArgumentException for a status outside {@link #STATUSES}: an unknown status must stop the caller,
     *                                  not silently count or not count
     */
    public static boolean counts(String status, boolean linkedToAccount) {
        if (status == null || !STATUSES.contains(status)) {
            throw new IllegalArgumentException("unknown order status: " + status);
        }
        return linkedToAccount && !"CANCELLED".equals(status);
    }
}

package com.platform1.discount.legacy;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.RepeatTier;
import java.time.Clock;
import java.util.Optional;

/**
 * The LEGACY read path: ask the order service on every page view, then derive the entitlement from the answer.
 *
 * <p>It keeps the legacy system's own, older definition: EVERY order counts, whatever its status and whether or not
 * it is linked to an account. That is what "has this user ordered before?" meant before the team wrote down the
 * first-order semantics (ADR 0001: cancelled orders and unlinked guest orders do not count). The precomputed path
 * follows ADR 0001, so the two paths disagree for exactly those users, and shadow mode is expected to find them.
 *
 * <p>Always returns a value (a user the order service does not know has no orders), so evaluate never falls back to
 * "unknown user" on this path.
 */
public class LegacyEntitlementReader implements EntitlementReader {

    private final OrderServiceClient orderService;
    private final Clock clock;

    public LegacyEntitlementReader(OrderServiceClient orderService, Clock clock) {
        this.orderService = orderService;
        this.clock = clock;
    }

    @Override
    public Optional<Entitlement> find(String userId) {
        int orders = orderService.orders(userId).orders().size();
        return Optional.of(new Entitlement(userId, orders == 0, RepeatTier.fromCountableOrders(orders), 0,
                clock.instant()));
    }
}

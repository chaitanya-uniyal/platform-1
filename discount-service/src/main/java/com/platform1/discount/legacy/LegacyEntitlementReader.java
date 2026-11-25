package com.platform1.discount.legacy;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.FirstOrderPolicy;
import com.platform1.discount.entitlement.RepeatTier;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * The LEGACY read path: ask the order service on every page view, then derive the entitlement from the answer.
 *
 * <p>It keeps the legacy system's own, older definition: EVERY order counts, whatever its status and whether or not
 * it is linked to an account. That is what "has this user ordered before?" meant before the team wrote down the
 * first-order semantics (ADR 0001: cancelled orders and unlinked guest orders do not count). The precomputed path
 * follows ADR 0001, so the two paths disagree for exactly those users, and shadow mode is expected to find them.
 *
 * <p>{@link #read} also re-reads the same order history under ADR 0001. That is not served; it is what a correct,
 * up-to-date precomputed path should say, so the shadow can tell an expected (definitional) disagreement from an
 * unexpected one.
 *
 * <p>Always returns a value (a user the order service does not know has no orders), so evaluate never falls back to
 * "unknown user" on this path.
 */
public class LegacyEntitlementReader implements EntitlementReader {

    /**
     * @param served  the legacy answer (every order counts): what the user is shown
     * @param current the same orders under the current definition (ADR 0001): what the precomputed path should say
     */
    public record Answer(Entitlement served, Entitlement current) {}

    private final OrderServiceClient orderService;
    private final Clock clock;

    public LegacyEntitlementReader(OrderServiceClient orderService, Clock clock) {
        this.orderService = orderService;
        this.clock = clock;
    }

    @Override
    public Optional<Entitlement> find(String userId) {
        return Optional.of(read(userId).served());
    }

    public Answer read(String userId) {
        OrderHistory history = orderService.orders(userId);
        int all = history.orders().size();
        int countable = (int) history.orders().stream()
                .filter(o -> FirstOrderPolicy.counts(o.status(), o.linkedToAccount()))
                .count();
        Instant now = clock.instant();
        return new Answer(entitlement(userId, all, now), entitlement(userId, countable, now));
    }

    private static Entitlement entitlement(String userId, int orders, Instant now) {
        return new Entitlement(userId, orders == 0, RepeatTier.fromCountableOrders(orders), 0, now);
    }
}

package com.platform1.discount.refresh.orders;

import com.platform1.discount.migration.seed.SyntheticUser;
import java.time.Instant;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * The SYNTHETIC order history of one user of the Initiative 2 population, consistent with the entitlement row the
 * toolkit seeded for that user: recomputing the entitlement from these orders gives back exactly its eligibility, tier
 * and version. That is what lets the refresh pipeline's output be compared with the existing table row for row.
 *
 * <p>For a user with n orders placed, c of them cancelled (from {@link SyntheticUser}):
 * <pre>
 *   order i (1..n) is CANCELLED  iff  floor(i*c/n) > floor((i-1)*c/n)     exactly c of them, spread evenly
 *   state_version(i) = i + floor(i*c/n)                                   a placement is one change, a cancellation
 *                                                                         (right after its placement) one more
 *   placed_at(i)     = registeredAt + (updatedAt - registeredAt) * i / n  the last order at the last activity
 * </pre>
 * So the last order's state_version is n + c, the population's {@code version}. Every value is a closed-form function
 * of (user, i): no random generator, the same history every time, any user computable alone. The model has no
 * refunds and no guest orders, because the Initiative 2 population has none; the table and the rules allow both.
 */
public final class OrderHistoryModel {

    private OrderHistoryModel() {
    }

    /** The user's orders in {@code order_seq} order (the primary-key order of the table). */
    public static Stream<SyntheticOrder> orders(SyntheticUser user) {
        long n = user.ordersPlaced();
        long c = user.cancelled();
        if (n > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("too many orders for one user: " + n);
        }
        long fromMs = user.registeredAt().toEpochMilli();
        long spanMs = user.updatedAt().toEpochMilli() - fromMs;
        return LongStream.rangeClosed(1, n).mapToObj(i -> {
            long cancelledSoFar = i * c / n;
            boolean cancelled = cancelledSoFar > (i - 1) * c / n;
            return new SyntheticOrder(user.userId(), (int) i, cancelled ? "CANCELLED" : "PLACED",
                    Instant.ofEpochMilli(fromMs + spanMs * i / n), i + cancelledSoFar);
        });
    }
}

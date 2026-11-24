package com.platform1.discount.legacy;

import com.platform1.discount.entitlement.OrderStatus;
import java.util.List;

/** The order service's answer to "what orders does this user have?" (the legacy read path's only input). */
public record OrderHistory(String userId, List<Order> orders) {

    public OrderHistory {
        orders = orders == null ? List.of() : List.copyOf(orders);
    }

    public record Order(String orderId, OrderStatus status, boolean linkedToAccount) {}
}

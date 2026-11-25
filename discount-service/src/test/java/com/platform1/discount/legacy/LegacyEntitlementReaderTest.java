package com.platform1.discount.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.OrderStatus;
import com.platform1.discount.entitlement.RepeatTier;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LegacyEntitlementReaderTest {

    private final OrderServiceClient client = mock(OrderServiceClient.class);
    private final LegacyEntitlementReader reader = new LegacyEntitlementReader(client,
            Clock.fixed(Instant.parse("2026-11-24T10:00:00Z"), ZoneOffset.UTC));

    private Entitlement withOrders(OrderHistory.Order... orders) {
        when(client.orders("u")).thenReturn(new OrderHistory("u", List.of(orders)));
        return reader.find("u").orElseThrow();
    }

    @Test
    void noOrdersMeansFirstOrderEligible() {
        assertThat(withOrders()).extracting(Entitlement::firstOrderEligible, Entitlement::repeatTier)
                .containsExactly(true, RepeatTier.NONE);
    }

    @Test
    void legacyCountsCancelledAndGuestOrdersUnlikeAdr0001() {
        Entitlement e = withOrders(new OrderHistory.Order("o1", OrderStatus.CANCELLED, true),
                new OrderHistory.Order("o2", OrderStatus.PLACED, false));
        assertThat(e.firstOrderEligible()).isFalse();             // ADR 0001 would say: still a first-time buyer
        assertThat(e.repeatTier()).isEqualTo(RepeatTier.BRONZE);  // 2 orders counted
    }

    @Test
    void theSameHistoryIsAlsoReadUnderAdr0001ForTheShadow() {
        when(client.orders("u")).thenReturn(new OrderHistory("u", List.of(
                new OrderHistory.Order("o1", OrderStatus.CANCELLED, true),
                new OrderHistory.Order("o2", OrderStatus.PLACED, false),
                new OrderHistory.Order("o3", OrderStatus.REFUNDED, true))));
        LegacyEntitlementReader.Answer answer = reader.read("u");
        assertThat(answer.served()).extracting(Entitlement::firstOrderEligible, Entitlement::repeatTier)
                .containsExactly(false, RepeatTier.SILVER);   // 3 orders, all counted
        assertThat(answer.current()).extracting(Entitlement::firstOrderEligible, Entitlement::repeatTier)
                .containsExactly(false, RepeatTier.BRONZE);   // only the refund counts
    }

    @Test
    void threeOrdersAreSilver() {
        OrderHistory.Order[] three = IntStream.range(0, 3)
                .mapToObj(i -> new OrderHistory.Order("o" + i, OrderStatus.PLACED, true))
                .toArray(OrderHistory.Order[]::new);
        assertThat(withOrders(three).repeatTier()).isEqualTo(RepeatTier.SILVER);
    }
}

package com.platform1.discount.entitlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class EntitlementTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-01-01T00:05:00Z");

    private static OrderStateChange change(OrderStatus status, int count, long version) {
        return new OrderStateChange("evt-" + version, "u1", "o1", status, count, version, T0);
    }

    @Test
    void newUserIsFirstOrderEligible() {
        Entitlement e = Entitlement.initial("u1", T0);
        assertThat(e.firstOrderEligible()).isTrue();
        assertThat(e.repeatTier()).isEqualTo(RepeatTier.NONE);
        assertThat(e.version()).isZero();
    }

    @Test
    void firstPlacedOrderEndsEligibility() {
        Entitlement e = Entitlement.initial("u1", T0).apply(change(OrderStatus.PLACED, 1, 1), NOW).orElseThrow();
        assertThat(e.firstOrderEligible()).isFalse();
        assertThat(e.repeatTier()).isEqualTo(RepeatTier.BRONZE);
        assertThat(e.version()).isEqualTo(1);
    }

    @Test
    void cancellingTheOnlyOrderRestoresEligibility() {
        Entitlement afterPlace = Entitlement.initial("u1", T0).apply(change(OrderStatus.PLACED, 1, 1), NOW).orElseThrow();
        Entitlement afterCancel = afterPlace.apply(change(OrderStatus.CANCELLED, 0, 2), NOW).orElseThrow();
        assertThat(afterCancel.firstOrderEligible()).isTrue();
    }

    @Test
    void refundedOrderStillCountsSoNoDiscountFarming() {
        // Order service reports the refunded order as still countable: count stays 1.
        Entitlement afterPlace = Entitlement.initial("u1", T0).apply(change(OrderStatus.PLACED, 1, 1), NOW).orElseThrow();
        Entitlement afterRefund = afterPlace.apply(change(OrderStatus.REFUNDED, 1, 2), NOW).orElseThrow();
        assertThat(afterRefund.firstOrderEligible()).isFalse();
    }

    @Test
    void duplicateEventIsIgnored() {
        Entitlement e = Entitlement.initial("u1", T0).apply(change(OrderStatus.PLACED, 1, 1), NOW).orElseThrow();
        assertThat(e.apply(change(OrderStatus.PLACED, 1, 1), NOW)).isEmpty();
    }

    @Test
    void staleEventArrivingLateDoesNotOverwriteNewerState() {
        // Events 1 (placed) and 2 (cancelled) arrive as 2, then 1. Final state must reflect 2.
        Entitlement e = Entitlement.initial("u1", T0);
        e = e.apply(change(OrderStatus.CANCELLED, 0, 2), NOW).orElseThrow();
        assertThat(e.apply(change(OrderStatus.PLACED, 1, 1), NOW)).isEmpty();
        assertThat(e.firstOrderEligible()).isTrue();
        assertThat(e.version()).isEqualTo(2);
    }

    @Test
    void changeForAnotherUserIsRejected() {
        OrderStateChange other = new OrderStateChange("e", "u2", "o", OrderStatus.PLACED, 1, 1, T0);
        assertThatThrownBy(() -> Entitlement.initial("u1", T0).apply(other, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void changeValidatesInput() {
        assertThatThrownBy(() -> new OrderStateChange(" ", "u1", "o", OrderStatus.PLACED, 1, 1, T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrderStateChange("e", "u1", "o", OrderStatus.PLACED, -1, 1, T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrderStateChange("e", "u1", "o", OrderStatus.PLACED, 1, 0, T0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** I2 Phase 8, drill 4: PostgreSQL rounds nanoseconds, the CQL path truncates; both must start from microseconds. */
    @Test
    void updatedAtIsTruncatedToMicrosecondsSoBothStoresConvertTheSameValue() {
        Instant nanos = Instant.parse("2026-12-02T17:26:46.589999700Z");   // PostgreSQL would store .590000

        Entitlement e = new Entitlement("u1", false, RepeatTier.SILVER, 92_000_892, nanos);

        assertThat(e.updatedAt()).isEqualTo(Instant.parse("2026-12-02T17:26:46.589999Z"));
        assertThat(Entitlement.initial("u1", nanos).updatedAt().getNano() % 1_000).isZero();
    }
}

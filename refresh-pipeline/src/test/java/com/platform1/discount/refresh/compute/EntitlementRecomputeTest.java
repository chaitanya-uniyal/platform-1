package com.platform1.discount.refresh.compute;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EntitlementRecomputeTest {

    @Test
    void cancelledOrdersDoNotCountRefundedOnesDo() {
        EntitlementRecompute r = new EntitlementRecompute("u1");
        r.add("PLACED", 1);
        r.add("CANCELLED", 3);
        r.add("REFUNDED", 5);

        assertThat(r.result()).isEqualTo(new RecomputedEntitlement("u1", false, "BRONZE", 5));
        assertThat(r.orders()).isEqualTo(3);
    }

    @Test
    void onlyCancelledOrdersLeaveTheUserEligible() {
        EntitlementRecompute r = new EntitlementRecompute("u1");
        r.add("CANCELLED", 2);
        assertThat(r.result()).isEqualTo(new RecomputedEntitlement("u1", true, "NONE", 2));
    }

    @Test
    void theVersionIsTheHighestWhateverTheOrderOfRows() {
        EntitlementRecompute r = new EntitlementRecompute("u1");
        for (long v : new long[] {7, 2, 9, 4, 1, 3, 5, 6, 8, 10}) {
            r.add("PLACED", v);
        }
        assertThat(r.result()).isEqualTo(new RecomputedEntitlement("u1", false, "GOLD", 10));
    }

    @Test
    void corruptRowsStopTheRecomputeInsteadOfBeingGuessed() {
        EntitlementRecompute r = new EntitlementRecompute("u1");
        assertThatThrownBy(() -> r.add("SHIPPED", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> r.add("PLACED", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(r::result).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new EntitlementRecompute(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}

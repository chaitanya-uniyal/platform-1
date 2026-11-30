package com.platform1.discount.migration.entitlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class RepeatTiersTest {

    @Test
    void thresholds() {
        assertThat(RepeatTiers.forCountableOrders(0)).isEqualTo("NONE");
        assertThat(RepeatTiers.forCountableOrders(1)).isEqualTo("BRONZE");
        assertThat(RepeatTiers.forCountableOrders(2)).isEqualTo("BRONZE");
        assertThat(RepeatTiers.forCountableOrders(3)).isEqualTo("SILVER");
        assertThat(RepeatTiers.forCountableOrders(9)).isEqualTo("SILVER");
        assertThat(RepeatTiers.forCountableOrders(10)).isEqualTo("GOLD");
        assertThatThrownBy(() -> RepeatTiers.forCountableOrders(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyTierItReturnsIsOneTheStoresAccept() {
        for (long n = 0; n <= 12; n++) {
            String tier = RepeatTiers.forCountableOrders(n);
            assertThat(new EntitlementRow("u", false, tier, 1, Instant.EPOCH).repeatTier()).isEqualTo(tier);
        }
    }
}

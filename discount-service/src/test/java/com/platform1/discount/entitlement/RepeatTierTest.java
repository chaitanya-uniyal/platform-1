package com.platform1.discount.entitlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class RepeatTierTest {

    @ParameterizedTest
    @CsvSource({"0,NONE", "1,BRONZE", "2,BRONZE", "3,SILVER", "9,SILVER", "10,GOLD", "500,GOLD"})
    void boundaries(int orders, RepeatTier expected) {
        assertThat(RepeatTier.fromCountableOrders(orders)).isEqualTo(expected);
    }

    @Test
    void rejectsNegative() {
        assertThatThrownBy(() -> RepeatTier.fromCountableOrders(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}

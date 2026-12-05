package com.platform1.discount.migration.entitlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CountableOrdersTest {

    @ParameterizedTest
    @CsvSource({
            "PLACED,    true,  true",
            "REFUNDED,  true,  true",
            "CANCELLED, true,  false",
            "PLACED,    false, false",
            "REFUNDED,  false, false",
            "CANCELLED, false, false"})
    void theFirstOrderDefinition(String status, boolean linked, boolean expected) {
        assertThat(CountableOrders.counts(status, linked)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "placed", "SHIPPED"})
    void anUnknownStatusIsRefusedNotGuessed(String status) {
        assertThatThrownBy(() -> CountableOrders.counts(status, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown order status");
    }
}

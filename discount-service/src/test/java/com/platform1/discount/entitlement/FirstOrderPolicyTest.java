package com.platform1.discount.entitlement;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FirstOrderPolicyTest {

    @ParameterizedTest(name = "{0}, linked={1} -> counts={2}")
    @CsvSource({
        "PLACED,true,true",
        "CANCELLED,true,false",
        "REFUNDED,true,true",
        "PLACED,false,false",
        "CANCELLED,false,false",
        "REFUNDED,false,false"
    })
    void matchesApprovedSemantics(OrderStatus status, boolean linked, boolean expected) {
        assertThat(FirstOrderPolicy.counts(status, linked)).isEqualTo(expected);
    }
}

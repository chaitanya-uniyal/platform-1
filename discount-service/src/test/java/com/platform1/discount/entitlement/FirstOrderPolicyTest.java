package com.platform1.discount.entitlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.entitlement.CountableOrders;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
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

    /** The shared rule (migration-core) knows exactly the statuses of this enum: a new status must be decided there. */
    @Test
    void theSharedRuleKnowsExactlyTheseStatuses() {
        assertThat(Arrays.stream(OrderStatus.values()).map(Enum::name).collect(Collectors.toSet()))
                .isEqualTo(CountableOrders.STATUSES);
    }
}

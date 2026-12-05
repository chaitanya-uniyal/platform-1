package com.platform1.discount.refresh.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class SeedOrdersPropertiesTest {

    @Test
    void asOfIsRequired() {
        SeedOrdersProperties p = new SeedOrdersProperties(10, 1.0, 4.0, 0.1, 730, 1, null, false);
        assertThatThrownBy(p::toParameters).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("seed.as-of");
    }

    @Test
    void valuesBecomeTheSameParametersAsTheToolkitsSeed() {
        Instant asOf = Instant.parse("2026-11-30T00:00:00Z");
        var parameters = new SeedOrdersProperties(10, 1.0, 4.0, 0.1, 730, 1, asOf, false).toParameters();
        assertThat(parameters.users()).isEqualTo(10);
        assertThat(parameters.asOf()).isEqualTo(asOf);
        assertThat(parameters.randomSeed()).isEqualTo(1);
    }
}

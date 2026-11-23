package com.platform1.discount.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PricingTest {

    @ParameterizedTest(name = "{0} at {1}% -> {2}")
    @CsvSource({
        "100.00,20.00,80.00",
        "19.99,15.00,16.99",   // discount 2.9985 -> 3.00 (HALF_UP) -> 16.99
        "0.05,50.00,0.02",     // discount 0.025 -> 0.03 (HALF_UP, not banker's 0.02) -> final 0.02
        "0.00,30.00,0.00",
        "10.00,0.00,10.00"
    })
    void roundsDiscountAmountHalfUp(String list, String percent, String expected) {
        assertThat(Pricing.finalPrice(new BigDecimal(list), new BigDecimal(percent)))
                .isEqualByComparingTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"100.00,20.00", "19.99,15.00", "0.07,33.33"})
    void resultAlwaysHasTwoDecimals(String list, String percent) {
        assertThat(Pricing.finalPrice(new BigDecimal(list), new BigDecimal(percent)).scale()).isEqualTo(2);
    }
}

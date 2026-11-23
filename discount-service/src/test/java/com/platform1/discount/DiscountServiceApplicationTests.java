package com.platform1.discount;

import com.platform1.discount.support.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfig.class)
class DiscountServiceApplicationTests {
    // Smoke test: if wiring is broken (bad config, missing bean), the whole suite fails early.
    @Test
    void contextLoads() {}
}

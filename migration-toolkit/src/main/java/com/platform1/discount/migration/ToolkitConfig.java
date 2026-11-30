package com.platform1.discount.migration;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ToolkitConfig {

    /** One clock for "now", replaceable in tests. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}

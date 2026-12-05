package com.platform1.discount.refresh;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class PipelineConfig {

    /** One clock for "now", replaceable in tests. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}

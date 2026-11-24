package com.platform1.discount.legacy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the legacy read path. Its reader is deliberately NOT the primary {@code EntitlementReader}: only the
 * rollout router picks it. The simulator is created only when {@code legacy.order-service.simulator.enabled=true}
 * (the "local" profile); tests provide their own.
 */
@Configuration
class LegacyConfig {

    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(name = "legacy.order-service.simulator.enabled", havingValue = "true")
    SimulatedOrderService simulatedOrderService(ObjectMapper json, LegacyProperties props) {
        return new SimulatedOrderService(json, props.simulator());
    }

    /** An explicit base URL wins; otherwise the in-process simulator, if there is one; otherwise calls fail (503). */
    @Bean
    OrderServiceClient orderServiceClient(LegacyProperties props, ObjectProvider<SimulatedOrderService> simulator,
                                          MeterRegistry metrics) {
        return new OrderServiceClient(() -> props.baseUrl() != null ? props.baseUrl()
                : simulator.stream().findFirst().map(SimulatedOrderService::baseUrl).orElse(null), props, metrics);
    }

    @Bean
    LegacyEntitlementReader legacyEntitlementReader(OrderServiceClient client, Clock clock) {
        return new LegacyEntitlementReader(client, clock);
    }
}

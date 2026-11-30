package com.platform1.discount.legacy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Wires the legacy read path. Its reader is deliberately NOT the primary {@code EntitlementReader}: only the
 * rollout router picks it. The simulator is created only when {@code legacy.order-service.simulator.enabled=true}
 * (the "local" profile); tests provide their own.
 *
 * <p>A missing order service is not a startup failure: the service runs at 100% precomputed without one. But then
 * the legacy path cannot answer, so lowering {@code rollout_pct} (shadow or kill switch) turns those users' requests
 * into 503s. That is logged loudly at startup.
 */
@Configuration
class LegacyConfig {

    private static final Logger log = LoggerFactory.getLogger(LegacyConfig.class);

    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(name = "legacy.order-service.simulator.enabled", havingValue = "true")
    SimulatedOrderService simulatedOrderService(ObjectMapper json, LegacyProperties props) {
        return new SimulatedOrderService(json, props.simulator());
    }

    /** An explicit base URL wins; otherwise the in-process simulator, if there is one; otherwise calls fail (503). */
    @Bean
    OrderServiceClient orderServiceClient(LegacyProperties props, ObjectProvider<SimulatedOrderService> simulator,
                                          RestClient.Builder builder, MeterRegistry metrics,
                                          @Value("${legacy.order-service.breaker.failure-threshold:5}") int breakerFailures,
                                          @Value("${legacy.order-service.breaker.open-for:5s}") Duration breakerOpenFor) {
        if (props.baseUrl() == null && simulator.getIfAvailable() == null) {
            log.warn("Legacy read path NOT configured (no legacy.order-service.base-url, no simulator): any "
                    + "rollout_pct below 100, including the kill switch, will answer 503 for the users it moves");
        }
        return new OrderServiceClient(() -> props.baseUrl() != null ? props.baseUrl()
                : simulator.stream().findFirst().map(SimulatedOrderService::baseUrl).orElse(null), props, builder,
                metrics, new CircuitBreaker(breakerFailures, breakerOpenFor, System::nanoTime));
    }

    @Bean
    LegacyEntitlementReader legacyEntitlementReader(OrderServiceClient client, Clock clock) {
        return new LegacyEntitlementReader(client, clock);
    }
}

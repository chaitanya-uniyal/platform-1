package com.platform1.discount.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.legacy.LegacyProperties;
import com.platform1.discount.legacy.SimulatedOrderService;
import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Real PostgreSQL, Redis and Kafka for integration tests. @ServiceConnection wires the datasource automatically.
 * Because every test class imports this same configuration, Spring reuses one context and one
 * container for the whole suite (fast), instead of one per class.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfig {

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>("postgres:16-alpine");
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    }

    /** The SIMULATED order service for the legacy read path, on a random port, fast by default (tests slow it down). */
    @Bean(initMethod = "start", destroyMethod = "stop")
    SimulatedOrderService simulatedOrderService(ObjectMapper json) {
        return new SimulatedOrderService(json, new LegacyProperties.Simulator(true, 0, 16,
                Duration.ofMillis(2), Duration.ZERO, 0.0));
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        // Pinned to 3.8.1: with 3.9.0, Testcontainers 1.21.4's listener setup fails at broker start with
        // "advertised.listeners cannot use the nonroutable meta-address 0.0.0.0" (reproduced 2026-11-23).
        return new KafkaContainer("apache/kafka:3.8.1");
    }
}

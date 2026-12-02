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

    public static final String REDIS_IMAGE = "redis:7.4.12-alpine";
    public static final String DRAGONFLY_IMAGE = "docker.dragonflydb.io/dragonflydb/dragonfly:v2.1.0";

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>("postgres:16-alpine");
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        // -Dtest.cache.server=dragonfly runs every integration test against Dragonfly instead (I2 Phase 7: the
        // compatibility check). Same flags as infra/docker-compose.yml; no version check (it reports deployment data).
        if ("dragonfly".equals(System.getProperty("test.cache.server"))) {
            return new GenericContainer<>(DRAGONFLY_IMAGE).withExposedPorts(6379)
                    .withCommand("--version_check=false", "--proactor_threads=2", "--maxmemory=512mb", "--dbfilename=");
        }
        return new GenericContainer<>(REDIS_IMAGE).withExposedPorts(6379);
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
        // 3.9.1. With 3.9.0, Testcontainers 1.21.4's listener setup failed at broker start with "advertised.listeners
        // cannot use the nonroutable meta-address 0.0.0.0" (2026-11-23); 3.9.1 passes with the same Testcontainers
        // (2026-12-01, open-issue sweep). Keep it equal to infra/docker-compose.yml.
        return new KafkaContainer("apache/kafka:3.9.1");
    }
}

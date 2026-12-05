package com.platform1.discount.refresh.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.throttle.ThrottleProperties;
import com.platform1.discount.refresh.worker.LeaseStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Reporting never stops a cycle: a database that cannot be read means no sample and no push, and no exception. */
class WorkTelemetryTest {

    @Test
    void anUnreadableDatabaseIsAWarningForTheSamplerAndThePush() {
        PGSimpleDataSource unreachable = new PGSimpleDataSource();
        unreachable.setUrl("jdbc:postgresql://127.0.0.1:1/none?connectTimeout=1");
        LeaseStore leases = new LeaseStore(unreachable, Duration.ofSeconds(10));
        AdaptiveThrottle throttle = new AdaptiveThrottle(new ThrottleProperties(10_000, 2_000, true, 100, 0.5, 1_000,
                Duration.ofSeconds(1), 500, 2));
        MetricsEndpoint off = new MetricsEndpoint(new StaticListableBeanFactory().getBeanProvider(
                PrometheusMeterRegistry.class), MetricsEndpointTest.properties(0, ""));

        for (String pushgateway : new String[] {"", "http://127.0.0.1:1"}) {
            MetricsProperties properties = MetricsEndpointTest.properties(0, pushgateway);
            WorkTelemetry telemetry = new WorkTelemetry(new SimpleMeterRegistry(), off, new OutcomePusher(properties),
                    properties);
            assertThatCode(() -> {
                try (WorkTelemetry.Session s = telemetry.open(unreachable, leases, 1, 2, throttle)) {
                    assertThat(s.metrics().rowsWritten()).isZero();
                }
            }).doesNotThrowAnyException();
        }
    }
}

package com.platform1.discount.refresh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPushgateway;
import com.platform1.discount.refresh.worker.LeaseStore;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The outcome reaches a real Pushgateway, replaces the previous one, and a push that cannot land never throws. */
class OutcomePusherIT {

    final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void clean() throws Exception {
        TestPushgateway.clear();
    }

    @Test
    void eachPushReplacesTheGroupAndPrometheusSeesTheLatest() throws Exception {
        OutcomePusher pusher = new OutcomePusher(MetricsEndpointTest.properties(9466, TestPushgateway.url() + "/"));
        assertThat(pusher.push(new CycleOutcome(7, new LeaseStore.Progress(10, 9, 0, 1, 0), null, null, null,
                Duration.ofHours(1)))).isTrue();
        assertThat(TestPushgateway.metrics()).contains("refresh_cycle_shards{instance=\"\",job=\"refresh_cycle\",state=\"failed\"} 1",
                "refresh_cycle_id{instance=\"\",job=\"refresh_cycle\"} 7").doesNotContain("refresh_cycle_last_success");

        assertThat(pusher.push(new CycleOutcome(7, new LeaseStore.Progress(10, 10, 0, 0, 0), 7L, 1_764_950_400.0, 61.5,
                Duration.ofHours(1)))).isTrue();
        assertThat(TestPushgateway.metrics()).contains(
                "refresh_cycle_shards{instance=\"\",job=\"refresh_cycle\",state=\"failed\"} 0",
                "refresh_cycle_last_duration_seconds{instance=\"\",job=\"refresh_cycle\"} 61.5",
                "refresh_cycle_last_success_timestamp_seconds{instance=\"\",job=\"refresh_cycle\"} 1.7649504e+09");
    }

    @Test
    void anUnreachableOrRefusingPushgatewayIsAWarning() {
        CycleOutcome o = new CycleOutcome(1, new LeaseStore.Progress(1, 1, 0, 0, 0), null, null, null, Duration.ofHours(1));
        assertThat(new OutcomePusher(MetricsEndpointTest.properties(9466, "http://127.0.0.1:1")).push(o)).isFalse();
        assertThat(new OutcomePusher(MetricsEndpointTest.properties(9466, TestPushgateway.url() + "/nothing-here"))
                .push(o)).isFalse();                                     // 404
        assertThat(new OutcomePusher(MetricsEndpointTest.properties(9466, "")).push(o)).isFalse();   // off
    }

    @Test
    void theOutcomeIsReadFromTheDatabase() throws Exception {
        LeaseStore leases = new LeaseStore(dataSource, Duration.ofSeconds(10));
        CycleOutcome none = CycleOutcome.read(dataSource, leases, 999_999, Duration.ofHours(24));
        assertThat(none.shards().total()).isZero();
        assertThat(none.interval()).isEqualTo(Duration.ofHours(24));
    }
}

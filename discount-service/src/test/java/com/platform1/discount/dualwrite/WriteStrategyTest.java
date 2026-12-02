package com.platform1.discount.dualwrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class WriteStrategyTest {

    @Test
    void theFourStrategiesSayWhereWritesGoAndWhoIsTheSourceOfTruth() {
        assertThat(WriteStrategy.OLD_ONLY.writesOld()).isTrue();
        assertThat(WriteStrategy.OLD_ONLY.writesNew()).isFalse();
        assertThat(WriteStrategy.DUAL_OLD_PRIMARY.writesNew()).isTrue();
        assertThat(WriteStrategy.DUAL_OLD_PRIMARY.newIsPrimary()).isFalse();
        assertThat(WriteStrategy.DUAL_NEW_PRIMARY.writesOld()).isTrue();
        assertThat(WriteStrategy.DUAL_NEW_PRIMARY.newIsPrimary()).isTrue();
        assertThat(WriteStrategy.NEW_ONLY.writesOld()).isFalse();
        assertThat(WriteStrategy.NEW_ONLY.newIsPrimary()).isTrue();
    }

    static DualWriteProperties props() {
        return new DualWriteProperties(List.of("localhost:9042"), "datacenter1", "discount", Duration.ofSeconds(1),
                Duration.ofMillis(50), Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofSeconds(2), 200, Duration.ofSeconds(2),
                Duration.ofSeconds(60));
    }

    @Test
    void aFailedLoadKeepsTheLastStrategyAndNothingLoadedMeansOldOnly() {
        JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        when(jdbc.sql(anyString()).param(anyString(), any()).query(String.class).single())
                .thenThrow(new IllegalStateException("database down"))      // nothing ever loaded
                .thenReturn("DUAL_OLD_PRIMARY")
                .thenThrow(new IllegalStateException("database down again"));
        AtomicLong nanos = new AtomicLong();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        WriteStrategySwitch sw = new WriteStrategySwitch(jdbc, metrics, props(), nanos::get, Runnable::run);

        assertThat(sw.current()).isEqualTo(WriteStrategy.OLD_ONLY);           // the pre-migration state
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        sw.current();                                                          // triggers the refresh (same thread)
        assertThat(sw.current()).isEqualTo(WriteStrategy.DUAL_OLD_PRIMARY);
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        sw.current();
        assertThat(sw.current()).isEqualTo(WriteStrategy.DUAL_OLD_PRIMARY);   // a blip never moves writes
        assertThat(metrics.counter("entitlement.write.strategy.load.failures").count()).isEqualTo(2);
        assertThat(metrics.get("entitlement.write.strategy").tag("strategy", "DUAL_OLD_PRIMARY").gauge().value()).isEqualTo(1);
    }

    @Test
    void anIdleInstancesGaugeFollowsTheRowWithoutAnyEvent() {
        JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        when(jdbc.sql(anyString()).param(anyString(), any()).query(String.class).single())
                .thenReturn("OLD_ONLY", "DUAL_OLD_PRIMARY");
        AtomicLong nanos = new AtomicLong();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        new WriteStrategySwitch(jdbc, metrics, props(), nanos::get, Runnable::run);   // nothing calls current()

        double oldOnly = metrics.get("entitlement.write.strategy").tag("strategy", "OLD_ONLY").gauge().value();
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());                             // the row changed meanwhile
        metrics.get("entitlement.write.strategy").tag("strategy", "OLD_ONLY").gauge().value();   // a scrape: refresh

        assertThat(oldOnly).isEqualTo(1);
        assertThat(metrics.get("entitlement.write.strategy").tag("strategy", "DUAL_OLD_PRIMARY").gauge().value()).isEqualTo(1);
        assertThat(metrics.get("entitlement.write.strategy").tag("strategy", "OLD_ONLY").gauge().value()).isZero();
    }
}

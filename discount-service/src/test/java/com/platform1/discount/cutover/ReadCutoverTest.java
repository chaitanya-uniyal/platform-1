package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.platform1.discount.dualwrite.NewStoreUnavailableException;
import com.platform1.discount.dualwrite.DualWriteProperties;
import com.platform1.discount.dualwrite.ScyllaConnection;
import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.dualwrite.WriteStrategySwitch;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.entitlement.SourceStore;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.FlagState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ReadCutoverTest {

    static final Instant T = Instant.parse("2026-12-01T10:00:00Z");

    static final Duration READ_TIMEOUT = Duration.ofMillis(50);
    static final DualWriteProperties PROPS = new DualWriteProperties(List.of("localhost:9042"), "datacenter1", "discount",
            Duration.ofSeconds(1), READ_TIMEOUT, Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofSeconds(2), 200,
            Duration.ofSeconds(2), Duration.ofSeconds(60));

    final EntitlementRepository old = mock(EntitlementRepository.class);
    final ScyllaConnection connection = mock(ScyllaConnection.class);
    final ScyllaEntitlementStore scylla = mock(ScyllaEntitlementStore.class);
    final WriteStrategySwitch strategy = mock(WriteStrategySwitch.class);
    final FeatureFlags flags = mock(FeatureFlags.class);
    final StoreShadow shadow = mock(StoreShadow.class);
    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final ReadCutover cutover = new ReadCutover(old, connection, strategy, flags, shadow, PROPS, metrics);

    final Entitlement inPostgres = new Entitlement("u1", false, RepeatTier.SILVER, 4, T);
    final EntitlementRow inScylla = new EntitlementRow("u1", false, "GOLD", 5, T);

    void given(WriteStrategy s, int pct) {
        given(s, pct, false);
    }

    void given(WriteStrategy s, int pct, boolean shadowOn) {
        when(strategy.current()).thenReturn(s);
        when(flags.state(Flag.NEW_STORE_READS)).thenReturn(new FlagState(pct, shadowOn));
        when(old.find("u1")).thenReturn(Optional.of(inPostgres));
    }

    Optional<Entitlement> read(String u) {
        return cutover.load(u, cutover.storeFor(u));   // as the cache calls it on a miss
    }

    double served(SourceStore s) {
        return metrics.timer("entitlement.store.read", "store", s.name().toLowerCase()).count();
    }

    double fallbacks(String reason) {
        return metrics.counter("entitlement.store.read.fallbacks", "reason", reason).count();
    }

    static Set<String> routedToScylla(int pct) {
        FlagState flag = new FlagState(pct, false);
        return IntStream.range(0, 20_000).mapToObj(i -> "usr-" + i)
                .filter(u -> ReadCutover.route(u, WriteStrategy.DUAL_OLD_PRIMARY, flag) == SourceStore.SCYLLA)
                .collect(Collectors.toSet());
    }

    @Test
    void theShareFollowsThePercentageAndOnlyGrows() {
        Set<String> at1 = routedToScylla(1), at10 = routedToScylla(10), at50 = routedToScylla(50);

        assertThat(at1.size() / 20_000.0).isBetween(0.007, 0.013);
        assertThat(at10.size() / 20_000.0).isBetween(0.09, 0.11);
        assertThat(at50.size() / 20_000.0).isBetween(0.48, 0.52);
        assertThat(at10).containsAll(at1);     // raising only adds users: nobody flips back and forth during the ramp
        assertThat(at50).containsAll(at10);
        assertThat(routedToScylla(0)).isEmpty();
        assertThat(routedToScylla(100)).hasSize(20_000);
    }

    @Test
    void theStrategyWinsOverTheFlag() {
        FlagState all = new FlagState(100, false), none = new FlagState(0, false);

        assertThat(ReadCutover.route("u1", WriteStrategy.OLD_ONLY, all)).isEqualTo(SourceStore.POSTGRES);   // ScyllaDB not written
        assertThat(ReadCutover.route("u1", WriteStrategy.NEW_ONLY, none)).isEqualTo(SourceStore.SCYLLA);    // PostgreSQL not written
        assertThat(ReadCutover.route("u1", WriteStrategy.DUAL_NEW_PRIMARY, all)).isEqualTo(SourceStore.SCYLLA);
        assertThat(ReadCutover.route("u1", WriteStrategy.DUAL_NEW_PRIMARY, none)).isEqualTo(SourceStore.POSTGRES);
    }

    @Test
    void aRoutedUserIsServedByScylla() {
        given(WriteStrategy.DUAL_OLD_PRIMARY, 100);
        when(connection.requireStore()).thenReturn(scylla);
        when(scylla.find("u1", READ_TIMEOUT)).thenReturn(Optional.of(inScylla));

        assertThat(read("u1")).hasValueSatisfying(e -> {
            assertThat(e.repeatTier()).isEqualTo(RepeatTier.GOLD);
            assertThat(e.version()).isEqualTo(5);
        });
        assertThat(served(SourceStore.SCYLLA)).isEqualTo(1);
        assertThat(served(SourceStore.POSTGRES)).isZero();
        verify(old, never()).find("u1");
    }

    @Test
    void atZeroNothingTouchesScylla() {
        given(WriteStrategy.DUAL_OLD_PRIMARY, 0);

        assertThat(read("u1")).contains(inPostgres);
        assertThat(served(SourceStore.POSTGRES)).isEqualTo(1);
        verify(connection, never()).requireStore();
    }

    @Test
    void whileBothStoresAreWrittenAScyllaFailureFallsBackToPostgres() {
        given(WriteStrategy.DUAL_NEW_PRIMARY, 100);
        when(connection.requireStore()).thenThrow(new NewStoreUnavailableException("not connected"));
        assertThat(read("u1")).contains(inPostgres);
        assertThat(fallbacks("not_connected")).isEqualTo(1);

        doReturn(scylla).when(connection).requireStore();   // when(...) would call the stub that throws
        when(scylla.find("u1", READ_TIMEOUT)).thenThrow(new DriverTimeoutException("slow"));
        assertThat(read("u1")).contains(inPostgres);
        assertThat(fallbacks("error")).isEqualTo(1);
        assertThat(served(SourceStore.POSTGRES)).isEqualTo(2);
    }

    @Test
    void underNewOnlyThereIsNothingToFallBackTo() {
        given(WriteStrategy.NEW_ONLY, 0);
        when(connection.requireStore()).thenReturn(scylla);
        when(scylla.find("u1", READ_TIMEOUT)).thenThrow(new DriverTimeoutException("slow"));

        assertThatThrownBy(() -> read("u1")).isInstanceOf(NewStoreUnavailableException.class)
                .hasMessageContaining("under NEW_ONLY").hasCauseInstanceOf(DriverTimeoutException.class);
        verify(old, never()).find("u1");
        assertThat(fallbacks("error")).isZero();
    }

    @Test
    void theShadowRunsOnlyWhenOnAndWhileBothStoresAreWritten() {
        given(WriteStrategy.DUAL_OLD_PRIMARY, 0, true);
        read("u1");
        verify(shadow).submit(eq("u1"), eq(SourceStore.POSTGRES), eq(Optional.of(inPostgres)), any());

        given(WriteStrategy.DUAL_OLD_PRIMARY, 0, false);
        read("u1");
        given(WriteStrategy.OLD_ONLY, 0, true);        // ScyllaDB is not written: every comparison would "differ"
        read("u1");
        verify(shadow, times(1)).submit(any(), any(), any(), any());
    }
}

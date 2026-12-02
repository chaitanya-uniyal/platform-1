package com.platform1.discount.migration.parity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/** How a ScyllaDB lookup that fails is classified (I2 Phase 8): an invalid row is a finding, anything else an error. */
class ParityComparerTest {

    static final EntitlementRow ROW = new EntitlementRow("u1", false, "GOLD", 4, Instant.parse("2026-12-02T12:00:00Z"));

    final OldStoreReader old = mock(OldStoreReader.class);
    final ScyllaEntitlementStore neu = mock(ScyllaEntitlementStore.class);
    final ParityComparer comparer = new ParityComparer(old, neu);

    @Test
    void aRowThatCannotBeMappedIsInvalidInNewWhetherOrNotTheFailureIsWrapped() {
        when(neu.findAsync("u1")).thenReturn(CompletableFuture.failedFuture(new IllegalArgumentException("version must be >= 1")));
        assertThat(comparer.fromOld(List.of(ROW))).singleElement()
                .satisfies(f -> assertThat(f.difference()).isEqualTo(Difference.INVALID_IN_NEW));

        when(neu.findAsync("u1")).thenReturn(CompletableFuture.failedFuture(
                new CompletionException(new IllegalArgumentException("repeatTier must be one of ..."))));
        when(old.find(List.of("u1"))).thenReturn(Map.of("u1", ROW));
        assertThat(comparer.recheck(List.of("u1"))).singleElement()
                .satisfies(f -> assertThat(f.difference()).isEqualTo(Difference.INVALID_IN_NEW));
    }

    @Test
    void anyOtherFailureOfTheStoreStillFailsTheComparison() {
        when(neu.findAsync("u1")).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("read timed out")));

        assertThatThrownBy(() -> comparer.fromOld(List.of(ROW))).isInstanceOf(CompletionException.class)
                .hasRootCauseMessage("read timed out");
    }

    @Test
    void noInvalidKeysNeedNoRead() {
        assertThat(comparer.invalidInNew(List.of())).isEmpty();
        verifyNoInteractions(old);
    }
}

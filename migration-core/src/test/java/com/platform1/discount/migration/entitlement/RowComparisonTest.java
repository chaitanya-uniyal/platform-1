package com.platform1.discount.migration.entitlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RowComparisonTest {

    static final Instant MICROS = Instant.parse("2026-11-30T11:24:53.491716Z");
    static final EntitlementRow OLD = new EntitlementRow("u1", false, "SILVER", 7, MICROS);

    static EntitlementRow neu(String tier, long version, Instant at) {
        return new EntitlementRow("u1", false, tier, version, at);
    }

    @Test
    void classifiesEveryKindOfDifference() {
        Instant millis = Instant.parse("2026-11-30T11:24:53.491Z");
        assertThat(RowComparison.compare(OLD, Optional.empty())).isEqualTo(Difference.MISSING_IN_NEW);
        assertThat(RowComparison.compare(OLD, Optional.of(neu("SILVER", 6, millis)))).isEqualTo(Difference.STALE_IN_NEW);
        assertThat(RowComparison.compare(OLD, Optional.of(neu("SILVER", 8, millis)))).isEqualTo(Difference.NEWER_IN_NEW);
        assertThat(RowComparison.compare(OLD, Optional.of(neu("GOLD", 7, millis)))).isEqualTo(Difference.SAME_VERSION_DIFFERENT);
        // The microseconds ScyllaDB cannot keep are not a difference; a different millisecond is.
        assertThat(RowComparison.compare(OLD, Optional.of(neu("SILVER", 7, millis)))).isEqualTo(Difference.EQUAL);
        assertThat(RowComparison.compare(OLD, Optional.of(neu("SILVER", 7, millis.plusMillis(1)))))
                .isEqualTo(Difference.SAME_VERSION_DIFFERENT);
    }

    @Test
    void eitherSideMayBeAbsent() {
        Instant millis = Instant.parse("2026-11-30T11:24:53.491Z");
        assertThat(RowComparison.compare(Optional.empty(), Optional.of(neu("SILVER", 7, millis)))).isEqualTo(Difference.MISSING_IN_OLD);
        assertThat(RowComparison.compare(Optional.of(OLD), Optional.empty())).isEqualTo(Difference.MISSING_IN_NEW);
        // A key that vanished from both stores between being chosen and being compared: nothing differs.
        assertThat(RowComparison.compare(Optional.empty(), Optional.empty())).isEqualTo(Difference.EQUAL);
    }

    @Test
    void everyClassButEqualIsAMismatch() {
        for (Difference d : Difference.values()) {
            assertThat(d.isMismatch()).as(d.name()).isEqualTo(d != Difference.EQUAL);
        }
    }
}

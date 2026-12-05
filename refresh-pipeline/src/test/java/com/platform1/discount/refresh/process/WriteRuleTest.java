package com.platform1.discount.refresh.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.compute.RecomputedEntitlement;
import com.platform1.discount.refresh.process.WriteRule.Stored;
import org.junit.jupiter.api.Test;

class WriteRuleTest {

    private static final RecomputedEntitlement SILVER_V7 = new RecomputedEntitlement("u", false, "SILVER", 7);

    @Test
    void aMissingRowOrAnOlderRowIsWritten() {
        assertThat(WriteRule.changes(null, SILVER_V7, 3)).isTrue();
        assertThat(WriteRule.changes(new Stored(false, "SILVER", 6, 9L), SILVER_V7, 3)).isTrue();   // history newer
    }

    @Test
    void aNewerRowOrAnEqualRowIsLeftAlone() {
        assertThat(WriteRule.changes(new Stored(true, "NONE", 8, null), SILVER_V7, 3)).isFalse();   // an event was newer
        assertThat(WriteRule.changes(new Stored(false, "SILVER", 7, null), SILVER_V7, 3)).isFalse(); // equal
        assertThat(WriteRule.changes(new Stored(false, "SILVER", 7, 2L), SILVER_V7, 3)).isFalse();
    }

    @Test
    void sameVersionOtherContentIsWrittenUnlessALaterCycleChangedIt() {
        assertThat(WriteRule.changes(new Stored(false, "GOLD", 7, null), SILVER_V7, 3)).isTrue();
        assertThat(WriteRule.changes(new Stored(false, "GOLD", 7, 3L), SILVER_V7, 3)).isTrue();    // its own output
        assertThat(WriteRule.changes(new Stored(true, "SILVER", 7, 2L), SILVER_V7, 3)).isTrue();
        assertThat(WriteRule.changes(new Stored(false, "GOLD", 7, 4L), SILVER_V7, 3)).isFalse();   // a later cycle's
    }
}

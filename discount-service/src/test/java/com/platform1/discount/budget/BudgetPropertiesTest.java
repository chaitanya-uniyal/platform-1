package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BudgetPropertiesTest {

    @Test
    void defaults() {
        BudgetProperties p = new BudgetProperties(null, null, null);
        assertThat(p.ledger()).isEqualTo("sql");
        assertThat(p.redemptionTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(p.inflightTtl()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void anInFlightEntryMustOutliveTheTransactionItTracks() {
        assertThatThrownBy(() -> new BudgetProperties("redis", Duration.ofSeconds(10), Duration.ofSeconds(15)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("inflight-ttl");
    }
}

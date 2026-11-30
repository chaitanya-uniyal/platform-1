package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ScyllaPropertiesTest {

    @Test
    void propertiesRejectUnsafeKeyspacesAndBadReplication() {
        assertThatThrownBy(() -> new ScyllaProperties("discount; DROP KEYSPACE x", 1)).hasMessageContaining("keyspace");
        assertThatThrownBy(() -> new ScyllaProperties(null, 1)).hasMessageContaining("keyspace");
        assertThatThrownBy(() -> new ScyllaProperties("discount", 0)).hasMessageContaining("replication");
        assertThat(new ScyllaProperties("discount_2", 3).replicationFactor()).isEqualTo(3);
    }
}

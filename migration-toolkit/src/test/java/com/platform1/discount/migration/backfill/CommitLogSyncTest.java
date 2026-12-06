package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CommitLogSyncTest {

    @Test
    void systemConfigValuesAreJson() {
        assertThat(CommitLogSync.unquote("\"periodic\"")).isEqualTo("periodic");
        assertThat(CommitLogSync.unquote("10000")).isEqualTo("10000");
        assertThat(CommitLogSync.unquote("\"")).isEqualTo("\"");
        assertThat(CommitLogSync.unquote(null)).isNull();
    }
}

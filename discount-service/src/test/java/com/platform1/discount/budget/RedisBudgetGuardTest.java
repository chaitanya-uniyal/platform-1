package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RedisBudgetGuardTest {

    @Test
    void aRunIdMustMatchExactly() {
        assertThat(RedisBudgetGuard.sameServer("abc", "abc")).isTrue();
        assertThat(RedisBudgetGuard.sameServer("abc", "abd")).isFalse();
        assertThat(RedisBudgetGuard.sameServer("abc", null)).isFalse();   // no marker: a new or emptied server
    }

    @Test
    void aStartTimeMayReadOneSecondApartButNoMore() {
        assertThat(RedisBudgetGuard.sameServer("start:1796220000", "start:1796220000")).isTrue();
        assertThat(RedisBudgetGuard.sameServer("start:1796220001", "start:1796220000")).isTrue();
        assertThat(RedisBudgetGuard.sameServer("start:1796219999", "start:1796220000")).isTrue();
        assertThat(RedisBudgetGuard.sameServer("start:1796220002", "start:1796220000")).isFalse();
        assertThat(RedisBudgetGuard.sameServer("start:1796220000", "1796220000")).isFalse();   // a Redis run_id seen before
        assertThat(RedisBudgetGuard.sameServer("start:1796220000", "start:garbage")).isFalse();
        assertThat(RedisBudgetGuard.sameServer("start:1796220000", null)).isFalse();
    }
}

package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BucketingTest {

    /**
     * Expected values come from an independent pure-Python MurmurHash3 x86_32 that first reproduced the published
     * vectors ("" seed 1 = 0x514e28b7, "test" = 0xba6bd213, "Hello, world!" = 0xc0363e43, the quick brown fox with
     * seed 0x9747b28c = 0x2fa826cd). Covers 0/1/2/3-byte tails, multi-byte UTF-8 and hashes whose signed value is
     * negative. Any language that reproduces these buckets assigns users exactly as this service does.
     */
    @ParameterizedTest(name = "{0} | {1} -> {3}")
    @CsvSource({
        "u1,exp-1,0x51eb53fa,54",
        "user-42,first-order-pct,0xf6722799,77",     // signed value is negative: floorMod would give 81
        "sim-u-000001,first-order-pct,0xf0701b59,73",
        "é,x,0xac201ddc,48"                           // é is two bytes in UTF-8
    })
    void matchesTheReferenceImplementation(String user, String experiment, String hex, int bucket) {
        assertThat(Integer.toUnsignedString(Bucketing.hash(user, experiment), 16)).isEqualTo(hex.substring(2));
        assertThat(Bucketing.bucket(user, experiment)).isEqualTo(bucket);
    }

    @Test
    void treatsTheHashAsUnsigned() {
        int signed = Bucketing.hash("user-42", "first-order-pct");
        assertThat(signed).isNegative();
        assertThat(Math.floorMod(signed, 100)).isEqualTo(81);   // what a signed implementation would compute
        assertThat(Bucketing.bucket("user-42", "first-order-pct")).isEqualTo(77);
    }

    @Test
    void mathAbsIsNotASafeWayToMakeAHashPositive() {
        assertThat(Math.abs(Integer.MIN_VALUE) % 100).isEqualTo(-48);   // why the code does not use it
    }

    @Test
    void isDeterministicAndInRange() {
        IntStream.range(0, 10_000).forEach(i -> {
            int b = Bucketing.bucket("user-" + i, "exp");
            assertThat(b).isBetween(0, Bucketing.BUCKETS - 1).isEqualTo(Bucketing.bucket("user-" + i, "exp"));
        });
    }

    @Test
    void separatorKeepsTheKeyUnambiguous() {
        assertThat(Bucketing.hash("ab", "c")).isNotEqualTo(Bucketing.hash("a", "bc"));
    }
}

package com.platform1.discount.experiment;

import java.nio.charset.StandardCharsets;
import org.apache.commons.codec.digest.MurmurHash3;

/**
 * Deterministic bucketing: {@code murmur3_x86_32(utf8(userId + "|" + experimentId), seed 0)}, read as an UNSIGNED
 * 32-bit number, modulo 100. The same user always lands in the same bucket of the same experiment, with no stored
 * assignment and no lookup, on every instance and in any language that implements Murmur3.
 *
 * <ul>
 *   <li>The experiment ID is part of the key, so a user's bucket in one experiment says nothing about another.</li>
 *   <li>{@code '|'} is not allowed in IDs, so the key is unambiguous ("ab"+"c" and "a"+"bc" differ).</li>
 *   <li>Unsigned, not {@code Math.abs}: {@code Math.abs(Integer.MIN_VALUE)} is negative, and {@code floorMod} of the
 *       signed value would give a different bucket than other languages that treat the hash as unsigned.</li>
 *   <li>Seed 0 is passed explicitly: commons-codec's one-argument {@code hash32x86(byte[])} uses seed 104729.</li>
 *   <li>Modulo bias: 2^32 is not a multiple of 100, so buckets 0-95 get one extra hash value out of ~43 million
 *       (a relative bias of about 2e-8, far below anything an experiment can detect).</li>
 * </ul>
 */
public final class Bucketing {

    public static final int BUCKETS = 100;
    static final char SEPARATOR = '|';

    private Bucketing() {}

    public static int bucket(String userId, String experimentId) {
        return (int) (Integer.toUnsignedLong(hash(userId, experimentId)) % BUCKETS);
    }

    static int hash(String userId, String experimentId) {
        byte[] key = (userId + SEPARATOR + experimentId).getBytes(StandardCharsets.UTF_8);
        return MurmurHash3.hash32x86(key, 0, key.length, 0);
    }
}

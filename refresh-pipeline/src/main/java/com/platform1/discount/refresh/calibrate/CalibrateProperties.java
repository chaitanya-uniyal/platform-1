package com.platform1.discount.refresh.calibrate;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code calibrate.*} (defaults in application.yml).
 *
 * @param candidateRanges the key space is cut into this many equal-user-count ranges to sample from
 * @param sampleRanges    evenly spaced candidates measured (typical users)
 * @param heavyRanges     the candidates with the most orders, measured too (they pin down the per-order cost)
 * @param warmupRanges    measured first and discarded (JIT, connections, caches)
 */
@ConfigurationProperties("calibrate")
public record CalibrateProperties(int candidateRanges, int sampleRanges, int heavyRanges, int warmupRanges) {

    public CalibrateProperties {
        if (candidateRanges < 3 || sampleRanges < 1 || heavyRanges < 0 || warmupRanges < 0
                || sampleRanges + heavyRanges < 3 || sampleRanges > candidateRanges) {
            throw new IllegalArgumentException("calibrate.*: need candidate-ranges >= 3, sample-ranges in "
                    + "1..candidate-ranges, heavy-ranges >= 0, sample + heavy >= 3, warmup-ranges >= 0");
        }
    }
}

package com.platform1.discount.refresh.process;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code process.*}: how one key range is processed (defaults in application.yml).
 *
 * @param batchSize entitlement upserts per write transaction
 * @param fetchSize order rows per round trip of the range's streaming read
 */
@ConfigurationProperties("process")
public record ProcessProperties(int batchSize, int fetchSize) {

    public ProcessProperties {
        if (batchSize < 1 || fetchSize < 1) {
            throw new IllegalArgumentException("process.batch-size and process.fetch-size must be >= 1");
        }
    }
}

package com.platform1.discount.refresh.oldjob;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code old-job.*} (defaults in application.yml).
 *
 * @param batchSize          entitlement upserts per write transaction
 * @param fetchSize          order rows per round trip of the one streaming read
 * @param progressEveryUsers a progress line every this many users
 */
@ConfigurationProperties("old-job")
public record OldJobProperties(int batchSize, int fetchSize, int progressEveryUsers) {

    public OldJobProperties {
        if (batchSize < 1 || fetchSize < 1 || progressEveryUsers < 1) {
            throw new IllegalArgumentException("old-job.batch-size, fetch-size and progress-every-users must be >= 1");
        }
    }
}

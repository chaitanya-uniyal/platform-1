package com.platform1.discount.migration.backfill;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code backfill.*} (defaults in application.yml).
 *
 * @param rowsPerSecond  rate limit on rows READ from PostgreSQL, to protect the live source
 * @param restart        delete the job's checkpoint and copy everything again (safe: writes are idempotent)
 * @param sampleShare    backfill-verify: share of PostgreSQL rows compared with ScyllaDB (0.001 = 0.1%)
 */
@ConfigurationProperties("backfill")
public record BackfillProperties(
        String jobId,
        int pageSize,
        double rowsPerSecond,
        int maxAttempts,
        Duration retryBackoff,
        int progressEveryPages,
        int queryTimeoutSeconds,
        boolean restart,
        double sampleShare) {

    public BackfillJob.Settings settings() {
        return new BackfillJob.Settings(jobId, pageSize, maxAttempts, retryBackoff, progressEveryPages);
    }
}

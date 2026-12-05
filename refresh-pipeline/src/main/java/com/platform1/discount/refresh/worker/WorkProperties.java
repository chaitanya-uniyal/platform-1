package com.platform1.discount.refresh.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code work.*} (defaults in application.yml).
 *
 * @param cycleId      the planned cycle to work on
 * @param workers      worker threads in this process (more processes may work on the same cycle)
 * @param leaseTtl     a lease not renewed for this long expires and its shard can be taken over
 * @param pollInterval how often an idle worker asks again while other workers still hold the remaining shards
 */
@ConfigurationProperties("work")
public record WorkProperties(long cycleId, int workers, Duration leaseTtl, Duration pollInterval) {
}

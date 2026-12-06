package com.platform1.discount.refresh.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code work.*} (defaults in application.yml).
 *
 * @param cycleId      the planned cycle to work on
 * @param workers      worker threads in this process (more processes may work on the same cycle)
 * @param leaseTtl     a lease not renewed by progress for this long expires and its shard can be taken over
 * @param pollInterval how often an idle worker asks again while other workers still hold the remaining shards
 * @param maxFailures  a shard that failed this many times is FAILED and taken out of the cycle
 * @param retryFailed  before starting, put the cycle's FAILED shards back to PENDING (after fixing the cause)
 * @param storeOutageWait how long a worker waits out an unavailable store before it gives up (sweep after I3a)
 */
@ConfigurationProperties("work")
public record WorkProperties(long cycleId, int workers, Duration leaseTtl, Duration pollInterval, int maxFailures,
                             boolean retryFailed, Duration storeOutageWait) {

    public WorkProperties {
        storeOutageWait = storeOutageWait == null ? Worker.DEFAULT_STORE_OUTAGE_WAIT : storeOutageWait;
    }
}

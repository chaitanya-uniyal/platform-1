package com.platform1.discount.consumer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * {@code events.orders-placed.*}.
 *
 * @param retention        how long Kafka keeps the topic's events (set on the topic, so the bound below is real)
 * @param dedupeRetention  how long an event ID stays in {@code processed_events}. Must be LONGER than
 *                         {@code retention}: an event can be redelivered for as long as Kafka still has it, and a
 *                         purged ID would let a redelivery through (the version guard would still stop it changing an
 *                         entitlement, but the dedupe table is the first line)
 * @param purgeInterval    how often {@link ProcessedEventsJanitor} runs
 * @param purgeBatch       rows deleted per statement (short transactions, no long lock on a hot table)
 */
@ConfigurationProperties(prefix = "events.orders-placed")
public record EventsProperties(String topic, int partitions, int maxAttempts, long retryDelayMs, Duration retention,
                               Duration dedupeRetention, Duration purgeInterval, int purgeBatch) {
    @ConstructorBinding   // two constructors: Spring binds through this one
    public EventsProperties {
        topic = topic == null ? "orders.placed" : topic;
        partitions = partitions <= 0 ? 3 : partitions;
        maxAttempts = maxAttempts <= 0 ? 4 : maxAttempts;
        retryDelayMs = retryDelayMs <= 0 ? 5000 : retryDelayMs;
        retention = retention == null ? Duration.ofDays(7) : retention;
        dedupeRetention = dedupeRetention == null ? Duration.ofDays(8) : dedupeRetention;
        purgeInterval = purgeInterval == null ? Duration.ofHours(1) : purgeInterval;
        purgeBatch = purgeBatch <= 0 ? 10_000 : purgeBatch;
        if (dedupeRetention.compareTo(retention) <= 0) {
            throw new IllegalArgumentException("events.orders-placed.dedupe-retention (" + dedupeRetention
                    + ") must be longer than the topic retention (" + retention + "): a redelivered event would no "
                    + "longer be recognised as a duplicate");
        }
    }

    /** The defaults, for tests. */
    public EventsProperties(String topic, int partitions, int maxAttempts, long retryDelayMs) {
        this(topic, partitions, maxAttempts, retryDelayMs, null, null, null, 0);
    }
}

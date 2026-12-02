package com.platform1.discount.dualwrite;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code dual-write.*}: the ScyllaDB connection and the outbox relay (defaults in application.yml).
 *
 * @param contactPoints        host:port of ScyllaDB nodes
 * @param requestTimeout       per ScyllaDB request; short, because the write path waits for it in DUAL_NEW_PRIMARY
 * @param readTimeout          per ScyllaDB read on the request path (read cutover, shadow reads); a read that takes
 *                             longer falls back to PostgreSQL while PostgreSQL is written (I2 Phase 8)
 * @param connectRetryInterval after a failed connection attempt, wait this long before the next (never on a request thread)
 * @param strategyRefreshAfter how long an instance may keep using the previous write strategy after a change
 * @param relayInterval        how often the relay looks for due outbox rows
 * @param relayBatch           outbox rows claimed per relay pass
 * @param relayMinAge          rows younger than this are left to the after-commit write still in flight
 * @param relayMaxBackoff      cap on the delay before retrying a row that failed
 */
@ConfigurationProperties("dual-write")
public record DualWriteProperties(
        List<String> contactPoints,
        String localDatacenter,
        String keyspace,
        Duration requestTimeout,
        Duration readTimeout,
        Duration connectRetryInterval,
        Duration strategyRefreshAfter,
        Duration relayInterval,
        int relayBatch,
        Duration relayMinAge,
        Duration relayMaxBackoff) {
}

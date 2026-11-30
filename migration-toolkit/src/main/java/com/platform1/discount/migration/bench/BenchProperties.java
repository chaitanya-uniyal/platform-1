package com.platform1.discount.migration.bench;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code bench.*}: the proof-of-concept benchmark (defaults in application.yml).
 *
 * @param store           postgres | cassandra | scylla | scylla-lwt
 * @param cqlContactPoint host:port of the CQL store (Cassandra and ScyllaDB are published on different host ports)
 */
@ConfigurationProperties("bench")
public record BenchProperties(
        String store,
        int rate,
        Duration warmup,
        Duration duration,
        double readShare,
        int workers,
        long seed,
        String cqlContactPoint,
        String cqlDatacenter,
        String keyspace,
        int loadInFlight) {

    static final Set<String> STORES = Set.of("postgres", "cassandra", "scylla", "scylla-lwt");

    public BenchProperties {
        if (!STORES.contains(store)) {
            throw new IllegalArgumentException("bench.store must be one of " + STORES + ", was " + store);
        }
    }

    public OpenLoopRunner.Settings settings() {
        return new OpenLoopRunner.Settings(rate, warmup, duration, readShare, workers, seed);
    }

    public InetSocketAddress contactPoint() {
        int colon = cqlContactPoint.lastIndexOf(':');
        if (colon < 1) {
            throw new IllegalArgumentException("bench.cql-contact-point must be host:port, was " + cqlContactPoint);
        }
        return new InetSocketAddress(cqlContactPoint.substring(0, colon), Integer.parseInt(cqlContactPoint.substring(colon + 1)));
    }
}

package com.platform1.discount.migration.scylla;

import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code scylla.*}: where the entitlement table lives. The connection itself is Spring Boot's
 * {@code spring.cassandra.*} (contact points, local datacenter, timeouts, consistency).
 *
 * @param keyspace          CQL keyspace (validated: it is concatenated into DDL)
 * @param replicationFactor copies of each row in the local datacenter: 1 on a laptop, 3 in production
 */
@ConfigurationProperties("scylla")
public record ScyllaProperties(String keyspace, int replicationFactor) {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,47}");

    public ScyllaProperties {
        if (keyspace == null || !IDENTIFIER.matcher(keyspace).matches()) {
            throw new IllegalArgumentException("scylla.keyspace must match " + IDENTIFIER + ", was " + keyspace);
        }
        if (replicationFactor < 1) {
            throw new IllegalArgumentException("scylla.replication-factor must be >= 1, was " + replicationFactor);
        }
    }
}

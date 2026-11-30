package com.platform1.discount.migration.bench;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * Cassandra or ScyllaDB (same CQL, same driver, same V1 table), with LOCAL_QUORUM (the Phase 2 choice).
 * <ul>
 *   <li>{@link Mode#TIMESTAMP}: the design ({@link ScyllaEntitlementStore}), {@code INSERT ... USING TIMESTAMP version}.</li>
 *   <li>{@link Mode#LWT}: the rejected alternative, a lightweight transaction {@code UPDATE ... IF version < ?} (Paxos).
 *       The benchmark users all exist, so the conditional update alone is enough here.</li>
 * </ul>
 */
public final class CqlStoreClient implements StoreClient {

    public enum Mode { TIMESTAMP, LWT }

    private final String name;
    private final CqlSession session;
    private final ScyllaEntitlementStore store;
    private final PreparedStatement lwt;
    private final Mode mode;

    public CqlStoreClient(String name, InetSocketAddress contactPoint, String datacenter, String keyspace, Mode mode) {
        this(name, session(contactPoint, datacenter), keyspace, mode);
    }

    CqlStoreClient(String name, CqlSession session, String keyspace, Mode mode) {
        this.name = name;
        this.session = session;
        this.mode = mode;
        this.store = new ScyllaEntitlementStore(session, keyspace);
        this.lwt = session.prepare("UPDATE " + keyspace + ".entitlements SET first_order_eligible = ?, repeat_tier = ?, "
                + "version = ?, updated_at = ? WHERE user_id = ? IF version < ?");
    }

    public static CqlSession session(InetSocketAddress contactPoint, String datacenter) {
        return CqlSession.builder()
                .addContactPoint(contactPoint)
                .withLocalDatacenter(datacenter)
                .withConfigLoader(DriverConfigLoader.programmaticBuilder()
                        .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, Duration.ofSeconds(2))
                        .withString(DefaultDriverOption.REQUEST_CONSISTENCY, "LOCAL_QUORUM")
                        .withString(DefaultDriverOption.REQUEST_SERIAL_CONSISTENCY, "LOCAL_SERIAL")
                        .withInt(DefaultDriverOption.CONNECTION_MAX_REQUESTS, 2048)
                        .build())
                .build();
    }

    CqlSession session() {
        return session;
    }

    @Override
    public boolean read(String userId) {
        return store.find(userId).isPresent();
    }

    @Override
    public void write(EntitlementRow row) {
        if (mode == Mode.TIMESTAMP) {
            store.upsert(row);
        } else {
            session.execute(lwt.bind(row.firstOrderEligible(), row.repeatTier(), row.version(), row.updatedAt(),
                    row.userId(), row.version()));
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void close() {
        session.close();
    }
}

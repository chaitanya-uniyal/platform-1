package com.platform1.discount.dualwrite;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.CqlSessionBuilder;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import com.datastax.oss.driver.api.core.metadata.NodeState;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * The ScyllaDB session, connected in the BACKGROUND and only when something needs it (OLD_ONLY never connects).
 * {@link #store()} never blocks: it returns the store if connected, otherwise starts a connection attempt on its own
 * thread (at most one per {@code dual-write.connect-retry-interval}) and returns empty. So a ScyllaDB outage costs the
 * Kafka consumer nothing in DUAL_OLD_PRIMARY (the outbox keeps the write), and fails fast in the new-primary strategies
 * (the event is retried), instead of waiting for a connect timeout on every event. Once connected, the driver itself
 * reconnects to nodes that go down and come back. Spring Boot's Cassandra auto-configuration is excluded: its session
 * bean and health indicator would tie the service's readiness to ScyllaDB.
 */
@Component
public class ScyllaConnection implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ScyllaConnection.class);

    private final DualWriteProperties props;
    private final ExecutorService connector = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "scylla-connect");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean connecting = new AtomicBoolean();
    private volatile long nextAttemptNanos = System.nanoTime();
    private volatile CqlSession session;
    private volatile ScyllaEntitlementStore store;
    private volatile boolean failing;

    public ScyllaConnection(DualWriteProperties props, MeterRegistry metrics) {
        this.props = props;
        Gauge.builder("entitlement.store.new.connected", this, c -> c.store == null ? 0 : 1)
                .description("1 when this instance has a ScyllaDB session").register(metrics);
        // Sweep after I3a (row 36): "connected" stayed 1 through a 120 s outage (I2 Phase 8). The driver's own view
        // of each node (UP or DOWN, from its connections and heartbeats) is the reachability a dashboard needs.
        Gauge.builder("entitlement.store.new.nodes.up", this, ScyllaConnection::nodesUp)
                .description("ScyllaDB nodes the driver sees UP (0 without a session)").register(metrics);
    }

    double nodesUp() {
        CqlSession s = session;
        return s == null ? 0
                : s.getMetadata().getNodes().values().stream().filter(n -> n.getState() == NodeState.UP).count();
    }

    public Optional<ScyllaEntitlementStore> store() {
        ScyllaEntitlementStore s = store;
        if (s == null) {
            maybeConnect();
        }
        return Optional.ofNullable(s);
    }

    /** The store, or an exception for the strategies where ScyllaDB is the source of truth. */
    public ScyllaEntitlementStore requireStore() {
        return store().orElseThrow(() -> new NewStoreUnavailableException("ScyllaDB is not connected (yet)"));
    }

    private void maybeConnect() {
        if (System.nanoTime() - nextAttemptNanos < 0 || !connecting.compareAndSet(false, true)) {
            return;
        }
        connector.execute(() -> {
            try {
                CqlSession s = build();
                store = new ScyllaEntitlementStore(s, props.keyspace());   // prepares statements: the table must exist
                session = s;
                if (failing) {
                    log.info("ScyllaDB connected again");
                }
                failing = false;
            } catch (RuntimeException e) {
                nextAttemptNanos = System.nanoTime() + props.connectRetryInterval().toNanos();
                if (!failing) {
                    log.warn("cannot connect to ScyllaDB ({}); retrying every {} (is the keyspace migrated? scylla-migrate)",
                            e.getMessage(), props.connectRetryInterval());
                }
                failing = true;
            } finally {
                connecting.set(false);
            }
        });
    }

    private CqlSession build() {
        CqlSessionBuilder b = CqlSession.builder().withLocalDatacenter(props.localDatacenter())
                .withConfigLoader(DriverConfigLoader.programmaticBuilder()
                        .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, props.requestTimeout())
                        .withDuration(DefaultDriverOption.CONNECTION_CONNECT_TIMEOUT, Duration.ofSeconds(5))
                        .withDuration(DefaultDriverOption.CONNECTION_INIT_QUERY_TIMEOUT, Duration.ofSeconds(5))
                        // an idle connection is checked every 5 s (default 30 s): a hung node shows as DOWN within
                        // about 10 s on entitlement.store.new.nodes.up
                        .withDuration(DefaultDriverOption.HEARTBEAT_INTERVAL, Duration.ofSeconds(5))
                        .withString(DefaultDriverOption.REQUEST_CONSISTENCY, "LOCAL_QUORUM")   // Phase 2 decision
                        .build());
        for (String cp : props.contactPoints()) {
            int colon = cp.lastIndexOf(':');
            b.addContactPoint(new InetSocketAddress(cp.substring(0, colon), Integer.parseInt(cp.substring(colon + 1))));
        }
        return b.build();
    }

    @Override
    public void destroy() {
        connector.shutdownNow();
        CqlSession s = session;
        if (s != null) {
            s.close();
        }
    }
}

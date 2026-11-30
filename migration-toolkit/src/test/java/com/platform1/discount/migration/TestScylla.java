package com.platform1.discount.migration;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import java.time.Duration;
import org.testcontainers.scylladb.ScyllaDBContainer;

/** A real single-node ScyllaDB, the same image as infra/docker-compose.yml, kept small (1 shard, 512 MB). */
public final class TestScylla {

    public static final String IMAGE = "scylladb/scylla:2026.3.6";
    public static final String DATACENTER = "datacenter1";

    private TestScylla() {
    }

    private static ScyllaDBContainer shared;

    /**
     * One node for every integration test in this JVM (Failsafe runs them in one JVM), started on first use and
     * removed by Testcontainers' reaper at exit: a ScyllaDB start costs about 30 s. Tests isolate themselves by
     * keyspace or by user ID, never by restarting the node.
     */
    public static synchronized ScyllaDBContainer shared() {
        if (shared == null) {
            shared = start();
        }
        return shared;
    }

    @SuppressWarnings("resource") // closed by the caller (or by Testcontainers' reaper at JVM exit)
    public static ScyllaDBContainer start() {
        ScyllaDBContainer scylla = new ScyllaDBContainer(IMAGE)
                // 1,000 network AIO blocks instead of 50,000: the Docker VM's 65,536 are shared by every ScyllaDB
                // on the machine (see infra/docker-compose.yml).
                .withCommand("--developer-mode=1", "--overprovisioned=1", "--smp=1", "--memory=512M",
                        "--max-networking-io-control-blocks=1000");
        scylla.start();
        return scylla;
    }

    public static CqlSession session(ScyllaDBContainer scylla) {
        return CqlSession.builder()
                .addContactPoint(scylla.getContactPoint())
                .withLocalDatacenter(DATACENTER)
                .withConfigLoader(DriverConfigLoader.programmaticBuilder()
                        .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, Duration.ofSeconds(10))
                        .withString(DefaultDriverOption.REQUEST_CONSISTENCY, "LOCAL_QUORUM")
                        .build())
                .build();
    }
}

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

    @SuppressWarnings("resource") // closed by the caller (or by Testcontainers' reaper at JVM exit)
    public static ScyllaDBContainer start() {
        ScyllaDBContainer scylla = new ScyllaDBContainer(IMAGE)
                .withCommand("--developer-mode=1", "--overprovisioned=1", "--smp=1", "--memory=512M");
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

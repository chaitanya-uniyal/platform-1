package com.platform1.discount.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.ToxiproxyContainer;

/**
 * Phase 6 open issue: pgjdbc's socketTimeout was configured (30 s in application.yml) but never tested against a
 * SILENT network partition, where packets stop and no reset arrives, so the client would otherwise wait forever.
 * PostgreSQL sits behind Toxiproxy; a "timeout" toxic with timeout 0 swallows every byte and never closes the
 * connection. The same pgjdbc property, at 2 s here, must turn the hang into an error after about 2 s.
 */
class SilentPartitionIT {

    static final Network network = Network.newNetwork();
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(network).withNetworkAliases("pg");
    static final ToxiproxyContainer toxiproxy = new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0").withNetwork(network);
    static Proxy proxy;

    @BeforeAll
    static void start() throws Exception {
        postgres.start();
        toxiproxy.start();
        proxy = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort()).createProxy("pg", "0.0.0.0:8666", "pg:5432");
    }

    @AfterAll
    static void stop() {
        toxiproxy.stop();
        postgres.stop();
        network.close();
    }

    /** The control: the same partition WITHOUT a socket timeout really hangs (so the error above is the timeout's). */
    @Test
    void withoutASocketTimeoutTheSamePartitionHangs() throws Exception {
        PGSimpleDataSource ds = dataSource(0);                     // 0 = wait forever (pgjdbc's default)
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            proxy.toxics().timeout("blackhole", ToxicDirection.DOWNSTREAM, 0);
            var query = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    s.execute("SELECT 1");
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(4_000);
            assertThat(query).isNotDone();                         // still waiting after 4 s
            proxy.toxics().get("blackhole").remove();
            proxy.disable();                                       // cut the connection so the thread ends
            assertThatThrownBy(() -> query.get(10, java.util.concurrent.TimeUnit.SECONDS)).isNotNull();
        } finally {
            proxy.enable();
        }
    }

    static PGSimpleDataSource dataSource(int socketTimeoutSeconds) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://" + toxiproxy.getHost() + ":" + toxiproxy.getMappedPort(8666) + "/" + postgres.getDatabaseName());
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        ds.setSocketTimeout(socketTimeoutSeconds);
        return ds;
    }

    @Test
    void theSocketTimeoutTurnsASilentPartitionIntoAnErrorInsteadOfAHang() throws Exception {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://" + toxiproxy.getHost() + ":" + toxiproxy.getMappedPort(8666) + "/" + postgres.getDatabaseName());
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        ds.setSocketTimeout(2);                                    // seconds, the property the service sets to 30
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            assertThat(s.execute("SELECT 1")).isTrue();           // healthy through the proxy
            proxy.toxics().timeout("blackhole", ToxicDirection.DOWNSTREAM, 0);   // the partition: answers vanish

            long started = System.nanoTime();
            assertThatThrownBy(() -> s.execute("SELECT 1")).isInstanceOf(SQLException.class)
                    .hasStackTraceContaining("SocketTimeoutException");
            long ms = (System.nanoTime() - started) / 1_000_000;
            assertThat(ms).isBetween(1_900L, 6_000L);              // bounded by the socket timeout, not forever
        } finally {
            proxy.toxics().getAll().forEach(t -> {
                try {
                    t.remove();
                } catch (java.io.IOException ignored) {
                    // the container is removed anyway
                }
            });
        }
    }
}

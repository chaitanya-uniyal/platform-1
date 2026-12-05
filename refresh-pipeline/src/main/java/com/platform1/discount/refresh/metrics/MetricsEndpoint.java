package com.platform1.discount.refresh.metrics;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@code GET /metrics} in Prometheus text format while the work command runs. The pipeline is a command-line
 * application with no web server, so this is the JDK's built-in HTTP server on one daemon thread: the same class as
 * migration-toolkit's {@code MetricsEndpoint} (copied, not shared: a third module for one class would be the larger
 * thing; HANDBOOK I3a Phase 8, decisions).
 *
 * <p>Metrics must never stop a cycle: a taken port (another work process on this host) is a warning and the command
 * runs without the endpoint. Without a Prometheus registry (Spring Boot turns export off under tests) it stays off.
 */
@Component
public class MetricsEndpoint implements AutoCloseable {

    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    private static final Logger log = LoggerFactory.getLogger(MetricsEndpoint.class);

    private final ObjectProvider<PrometheusMeterRegistry> registry;
    private final MetricsProperties properties;
    private HttpServer server;
    private ExecutorService executor;

    public MetricsEndpoint(ObjectProvider<PrometheusMeterRegistry> registry, MetricsProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    /** Starts serving if enabled and not yet started; returns the bound port, empty if off or the bind failed. */
    public synchronized OptionalInt start() {
        if (server != null) {
            return OptionalInt.of(server.getAddress().getPort());
        }
        PrometheusMeterRegistry prometheus = registry.getIfAvailable();
        if (!properties.endpointEnabled() || prometheus == null) {
            return OptionalInt.empty();
        }
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress(properties.address(), properties.port()), 0);
            s.createContext("/metrics", exchange -> scrape(prometheus, exchange));
            executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "metrics-endpoint");
                t.setDaemon(true);   // never keeps the JVM alive after the command
                return t;
            });
            s.setExecutor(executor);
            s.start();
            server = s;
            int port = s.getAddress().getPort();
            log.info("metrics at http://{}:{}/metrics", properties.address(), port);
            return OptionalInt.of(port);
        } catch (IOException e) {
            log.warn("metrics endpoint not started ({}:{}: {}); the command runs without it. Another work process may "
                    + "hold the port: pass --refresh.metrics.port=9467", properties.address(), properties.port(), e.getMessage());
            return OptionalInt.empty();
        }
    }

    private static void scrape(PrometheusMeterRegistry registry, HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] body = registry.scrape().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
            server = null;
        }
    }
}

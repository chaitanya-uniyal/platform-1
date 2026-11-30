package com.platform1.discount.migration.metrics;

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
 * {@code GET /metrics} in Prometheus text format, for the commands that run long enough to be scraped (parity
 * sampling, the full parity scan, the backfill, the reconcile sweep). The toolkit is a command-line application with
 * no web server; a servlet container for one read-only endpoint would be the larger thing to run, so this is the JDK's
 * built-in HTTP server on one daemon thread, the pattern Micrometer documents for applications without a framework.
 *
 * <p>Started on demand by a command, never by default (a one-shot seed has nothing to be scraped). Metrics must never
 * stop a migration: if the port is taken (another toolkit command is running), the command logs a warning and runs
 * without the endpoint. Under {@code @SpringBootTest} Spring Boot turns metrics export off, so there is no Prometheus
 * registry and the endpoint stays off as well.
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
        if (!properties.enabled() || prometheus == null) {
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
            log.warn("metrics endpoint not started ({}:{}: {}); the command runs without it. Another toolkit command "
                    + "may hold the port: pass --toolkit.metrics.port=9465", properties.address(), properties.port(), e.getMessage());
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

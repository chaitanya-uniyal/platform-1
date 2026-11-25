package com.platform1.discount.legacy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A SIMULATED order service: the system the legacy read path depends on. It is a separate HTTP server on its own
 * port (JDK {@code HttpServer}, no extra dependency), so calls go over a real socket with real timeouts, and it is
 * deliberately slow ({@code latency + random(0, jitter)} per call) to stand in for an order database that is
 * absorbing browse traffic. Orders live in memory and are seeded by tests or over HTTP.
 *
 * <ul>
 *   <li>{@code GET /users/{id}/orders} → {@code {"userId":..,"orders":[{"orderId","status","linkedToAccount"}]}};
 *       an unknown user has no orders.</li>
 *   <li>{@code PUT /users/{id}/orders} with the same body → 204 (seeding).</li>
 *   <li>A share {@code failureRate} of GETs is answered with 503.</li>
 * </ul>
 *
 * Latency and failure rate can be changed at runtime (experiments do). Never part of the production path.
 */
public class SimulatedOrderService {

    private static final Logger log = LoggerFactory.getLogger(SimulatedOrderService.class);
    private static final String PREFIX = "/users/";

    private final ObjectMapper json;
    private final int requestedPort;
    private final int threads;
    private final Map<String, List<OrderHistory.Order>> orders = new ConcurrentHashMap<>();
    private final AtomicLong calls = new AtomicLong();
    private volatile String lastCorrelationId;
    private volatile Duration latency;
    private volatile Duration jitter;
    private volatile double failureRate;
    private HttpServer server;
    private ExecutorService executor;

    public SimulatedOrderService(ObjectMapper json, LegacyProperties.Simulator settings) {
        this.json = json;
        this.requestedPort = settings.port();
        this.threads = settings.threads();
        this.latency = settings.latency();
        this.jitter = settings.jitter();
        this.failureRate = settings.failureRate();
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            return;
        }
        executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "order-service-sim");
            t.setDaemon(true);
            return t;
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", requestedPort), 512);
        server.setExecutor(executor);
        server.createContext(PREFIX, this::handle);
        server.start();
        log.info("SIMULATED order service listening on {} (latency {} + up to {}, failure rate {})", baseUrl(),
                latency, jitter, failureRate);
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
            server = null;
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void put(String userId, List<OrderHistory.Order> userOrders) {
        orders.put(userId, List.copyOf(userOrders));
    }

    public void clear() {
        orders.clear();
    }

    public void setLatency(Duration latency, Duration jitter) {
        this.latency = latency;
        this.jitter = jitter;
    }

    public void setFailureRate(double failureRate) {
        this.failureRate = failureRate;
    }

    /** GET calls served so far (tests use it to prove a path did or did not call the order service). */
    public long calls() {
        return calls.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (!path.startsWith(PREFIX) || !path.endsWith("/orders")) {
                respond(exchange, 404, null);
                return;
            }
            String userId = path.substring(PREFIX.length(), path.length() - "/orders".length());
            switch (exchange.getRequestMethod()) {
                case "GET" -> get(exchange, userId);
                case "PUT" -> {
                    OrderHistory body;
                    try {
                        body = json.readValue(exchange.getRequestBody(), OrderHistory.class);
                    } catch (IOException e) {
                        respond(exchange, 400, null);
                        return;
                    }
                    put(userId, body.orders());
                    respond(exchange, 204, null);
                }
                default -> respond(exchange, 405, null);
            }
        } catch (RuntimeException e) {
            log.warn("Simulated order service failed", e);
        }
    }

    /** The X-Correlation-Id header of the last GET (tests use it to prove the ID is propagated). */
    public String lastCorrelationId() {
        return lastCorrelationId;
    }

    private void get(HttpExchange exchange, String userId) throws IOException {
        lastCorrelationId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
        calls.incrementAndGet();
        sleep();
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            respond(exchange, 503, null);
            return;
        }
        byte[] body = json.writeValueAsBytes(new OrderHistory(userId, orders.getOrDefault(userId, List.of())));
        respond(exchange, 200, body);
    }

    private void sleep() {
        long millis = latency.toMillis() + (jitter.isZero() ? 0 : ThreadLocalRandom.current().nextLong(jitter.toMillis() + 1));
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public String toString() {
        return "SimulatedOrderService" + (server == null ? "(stopped)" : "(" + baseUrl() + ")");
    }
}

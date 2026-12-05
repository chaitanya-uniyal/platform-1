package com.platform1.discount.refresh;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** A real Prometheus Pushgateway (the image of infra/docker-compose.yml), started once per JVM. */
public final class TestPushgateway {

    private static GenericContainer<?> container;
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private TestPushgateway() {
    }

    @SuppressWarnings("resource") // stopped by Testcontainers' reaper at JVM exit
    public static synchronized String url() {
        if (container == null) {
            GenericContainer<?> started = new GenericContainer<>("prom/pushgateway:v1.11.1").withExposedPorts(9091)
                    .waitingFor(Wait.forHttp("/-/ready").forStatusCode(200));
            started.start();
            container = started;
        }
        return "http://" + container.getHost() + ":" + container.getMappedPort(9091);
    }

    /** What Prometheus would scrape from it. */
    public static String metrics() throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url() + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Deletes the refresh_cycle group (a clean start for a test). */
    public static void clear() throws IOException, InterruptedException {
        HTTP.send(HttpRequest.newBuilder(URI.create(url() + "/metrics/job/refresh_cycle")).DELETE().build(),
                HttpResponse.BodyHandlers.discarding());
    }
}

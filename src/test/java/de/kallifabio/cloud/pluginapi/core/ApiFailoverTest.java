package de.kallifabio.cloud.pluginapi.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ApiFailoverTest {

    private final AtomicInteger primaryPosts = new AtomicInteger();

    private HttpServer server(boolean standby) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (standby) {
                exchange.getResponseHeaders().set("X-Cloud-Standby", "true");
            } else {
                primaryPosts.incrementAndGet();
            }
            byte[] body = (exchange.getRequestURI() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(standby ? 503 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void skipsDeadAndStandbyMastersAndStaysOnThePrimary() throws Exception {
        String dead;
        try (ServerSocket socket = new ServerSocket(0)) {
            dead = "http://127.0.0.1:" + socket.getLocalPort();
        }
        HttpServer standby = server(true);
        HttpServer primary = server(false);
        try {
            ApiFailover failover = new ApiFailover(dead, List.of(url(standby), url(primary) + "/"));
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder(URI.create(dead + "/api/v1/x?a=1"))
                    .POST(HttpRequest.BodyPublishers.ofString("payload")).build();

            HttpResponse<String> response = failover.send(client, request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("/api/v1/x?a=1 payload", response.body(), "path, query and body are kept");
            assertEquals(url(primary), failover.current());

            failover.send(client, request, HttpResponse.BodyHandlers.ofString());
            assertEquals(2, primaryPosts.get(), "one execution per request");
        } finally {
            standby.stop(0);
            primary.stop(0);
        }
    }

    @Test
    void onlyStandbyMastersReturnTheStandbyAnswer() throws Exception {
        HttpServer standby = server(true);
        try {
            ApiFailover failover = new ApiFailover(url(standby), List.of());
            HttpRequest request = HttpRequest.newBuilder(URI.create(url(standby) + "/y")).build();
            assertEquals(503, failover.send(HttpClient.newHttpClient(), request, HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally {
            standby.stop(0);
        }
    }
}

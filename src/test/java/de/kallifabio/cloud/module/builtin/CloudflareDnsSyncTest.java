package de.kallifabio.cloud.module.builtin;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Spricht gegen einen lokalen Stub, der die Cloudflare-DNS-API (Auswahl) nachbildet. */
class CloudflareDnsSyncTest {

    private static final String NAME = "mc.example.com";
    private final Gson gson = new Gson();
    private final Map<String, JsonObject> records = new LinkedHashMap<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private final AtomicInteger ids = new AtomicInteger();
    private HttpServer server;
    private CloudflareDnsSync sync;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/zones/Z/dns_records", exchange -> {
            authHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            synchronized (records) {
                if ("GET".equals(method)) {
                    String query = exchange.getRequestURI().getQuery();
                    String type = param(query, "type");
                    String name = param(query, "name");
                    JsonArray result = new JsonArray();
                    records.values().stream()
                            .filter(r -> r.get("type").getAsString().equals(type) && r.get("name").getAsString().equals(name))
                            .forEach(result::add);
                    response.add("result", result);
                } else if ("POST".equals(method)) {
                    JsonObject body = gson.fromJson(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonObject.class);
                    String id = "r" + ids.incrementAndGet();
                    body.addProperty("id", id);
                    if (!body.has("content")) {
                        body.addProperty("content", "0 5 " + body.getAsJsonObject("data").get("port").getAsInt() + " " + NAME);
                    }
                    records.put(id, body);
                } else if ("DELETE".equals(method)) {
                    records.remove(path.substring(path.lastIndexOf('/') + 1));
                }
            }
            byte[] bytes = gson.toJson(response).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        sync = new CloudflareDnsSync("http://127.0.0.1:" + server.getAddress().getPort(), "secret-token", "Z", NAME, 60);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String param(String query, String key) {
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equals(key)) {
                return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static Set<String> set(String... values) {
        return new LinkedHashSet<>(List.of(values));
    }

    private List<String> contents(String type) {
        List<String> result = new ArrayList<>();
        synchronized (records) {
            records.values().stream().filter(r -> r.get("type").getAsString().equals(type))
                    .forEach(r -> result.add(r.get("content").getAsString()));
        }
        return result;
    }

    @Test
    void createsARecordsAndMarksThemManaged() throws Exception {
        var result = sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5", "203.0.113.6"), Set.of(), Set.of(), false));

        assertEquals(2, result.created());
        assertEquals(List.of("203.0.113.5", "203.0.113.6"), contents("A"));
        records.values().forEach(r -> assertEquals("kallicloud-managed", r.get("comment").getAsString()));
        records.values().forEach(r -> assertFalse(r.get("proxied").getAsBoolean()));
    }

    @Test
    void secondRunIsANoOpAndRemovedProxyDisappears() throws Exception {
        sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5", "203.0.113.6"), Set.of(), Set.of(), false));

        assertFalse(sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5", "203.0.113.6"), Set.of(), Set.of(), false)).changed());

        var result = sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), Set.of(), Set.of(), false));
        assertEquals(1, result.deleted());
        assertEquals(List.of("203.0.113.5"), contents("A"));
    }

    @Test
    void foreignRecordsAreNeverDeleted() throws Exception {
        JsonObject foreign = new JsonObject();
        foreign.addProperty("id", "foreign");
        foreign.addProperty("type", "A");
        foreign.addProperty("name", NAME);
        foreign.addProperty("content", "198.51.100.9");
        foreign.addProperty("comment", "handmade");
        records.put("foreign", foreign);

        sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), Set.of(), Set.of(), false));
        sync.sync(new CloudflareDnsSync.Desired(Set.of(), Set.of(), Set.of(), false));

        assertTrue(records.containsKey("foreign"));
        assertEquals(List.of("198.51.100.9"), contents("A"));
    }

    @Test
    void managesAaaaAndSrvRecords() throws Exception {
        sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), set("2a01:4f8::1"), Set.of(25565, 25566), true));

        assertEquals(List.of("2a01:4f8::1"), contents("AAAA"));
        long srv = records.values().stream().filter(r -> r.get("type").getAsString().equals("SRV")).count();
        assertEquals(2, srv);
        JsonObject data = records.values().stream().filter(r -> r.get("type").getAsString().equals("SRV"))
                .findFirst().orElseThrow().getAsJsonObject("data");
        assertEquals("_minecraft", data.get("service").getAsString());
        assertEquals(NAME, data.get("target").getAsString());

        // Proxy auf Port 25566 faellt weg -> nur dieser SRV-Record verschwindet
        var result = sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), set("2a01:4f8::1"), Set.of(25565), true));
        assertEquals(1, result.deleted());
    }

    @Test
    void srvIsLeftAloneWhenDisabled() throws Exception {
        sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), Set.of(), Set.of(25565), false));
        assertTrue(records.values().stream().noneMatch(r -> r.get("type").getAsString().equals("SRV")));
    }

    @Test
    void sendsTokenOnlyAsBearerHeader() throws Exception {
        sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), Set.of(), Set.of(), false));
        assertTrue(authHeaders.stream().allMatch("Bearer secret-token"::equals));
    }

    @Test
    void errorMessagesNeverContainTheToken() {
        sync = new CloudflareDnsSync("http://127.0.0.1:" + server.getAddress().getPort() + "/wrong", "secret-token", "Z", NAME, 60);
        Exception e = assertThrows(Exception.class, () -> sync.sync(new CloudflareDnsSync.Desired(set("203.0.113.5"), Set.of(), Set.of(), false)));
        assertFalse(String.valueOf(e.getMessage()).contains("secret-token"));
    }

    @Test
    void ipv6Detection() {
        assertTrue(CloudflareDnsPlanner.isPublicIpv6("2a01:4f8::1"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6("::1"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6("fe80::1"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6("fd00::1"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6("2001:db8::1"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6("203.0.113.5"));
        assertFalse(CloudflareDnsPlanner.isPublicIpv6(null));
    }
}

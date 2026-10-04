package de.kallifabio.cloud.api;

import com.google.gson.Gson;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.kallifabio.cloud.data.LobbyProfileStore;
import de.kallifabio.cloud.master.ServerInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;

class LobbyProfileApiIntegrationTest {

    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final String UUID1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String UUID2 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";

    @TempDir
    static Path tmp;

    private static CloudHttpServer server;
    private static HikariDataSource ds;
    private static String baseUrl;
    private static String admin;
    private static String viewer;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void boot() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tmp.resolve("api.db").toString().replace("\\", "/"));
        hc.setMaximumPoolSize(5);
        ds = new HikariDataSource(hc);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            LobbyProfileStore.createTables(s, false);
        }
        server = new CloudHttpServer();
        server.lobbyStoreOverride = new LobbyProfileStore(ds, false);
        baseUrl = "http://localhost:" + server.getPort() + "/api/v1";
        Field f = CloudHttpServer.class.getDeclaredField("apiKeys");
        f.setAccessible(true);
        Map<String, String> keys = (Map<String, String>) f.get(server);
        admin = keys.get("admin");
        viewer = keys.get("dashboard");
        waitReady();
    }

    @AfterAll
    static void shutdown() {
        if (server != null) {
            server.stop();
        }
        if (ds != null) {
            ds.close();
        }
    }

    @Test
    void roleGatingAndAuth() throws Exception {
        Assertions.assertEquals(200, send("GET", "/lobby/profile?playerUuid=" + UUID1, viewer, null).statusCode());
        Assertions.assertEquals(401, send("GET", "/lobby/profile?playerUuid=" + UUID1, "wrong", null).statusCode());
        Assertions.assertEquals(403, send("POST", "/lobby/profile/update", viewer, "{\"playerUuid\":\"" + UUID1 + "\"}").statusCode());
        Assertions.assertEquals(403, send("POST", "/lobby/profile/spend", viewer, "{\"playerUuid\":\"" + UUID1 + "\",\"amount\":1}").statusCode());
        Assertions.assertEquals(200, send("POST", "/lobby/profile/update", admin, "{\"playerUuid\":\"" + UUID1 + "\"}").statusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void profileUpdateSpendAndLeaderboardFlow() throws Exception {
        HttpResponse<String> unknown = send("GET", "/lobby/profile?playerUuid=" + UUID2, viewer, null);
        Assertions.assertEquals(200, unknown.statusCode());
        Assertions.assertEquals(false, GSON.fromJson(unknown.body(), Map.class).get("exists"));

        String body = "{\"playerUuid\":\"" + UUID2 + "\",\"name\":\"Tester\",\"requestId\":\"rq-1\","
                + "\"add\":{\"coins\":100,\"xp\":5},\"max\":{\"cookies_total\":1234},\"min\":{\"parkour_best_ms\":43210},"
                + "\"set\":{\"k\":1},\"ownedAdd\":[\"PET_DOG\"],"
                + "\"docs\":{\"cookies\":{\"baseVersion\":0,\"json\":\"{\\\"a\\\":1}\"}}}";
        HttpResponse<String> r = send("POST", "/lobby/profile/update", admin, body);
        Assertions.assertEquals(200, r.statusCode());
        Map<String, Object> m = GSON.fromJson(r.body(), Map.class);
        Assertions.assertEquals(true, m.get("exists"));
        Assertions.assertEquals(false, m.get("duplicate"));
        Assertions.assertEquals(List.of(), m.get("conflicts"));
        Assertions.assertEquals(100.0, ((Map<String, Object>) m.get("stats")).get("coins"));
        Assertions.assertEquals(List.of("PET_DOG"), m.get("owned"));
        Map<String, Object> cookies = (Map<String, Object>) ((Map<String, Object>) m.get("docs")).get("cookies");
        Assertions.assertEquals(1.0, cookies.get("version"));
        Assertions.assertEquals("{\"a\":1}", cookies.get("json"));

        Map<String, Object> dup = GSON.fromJson(send("POST", "/lobby/profile/update", admin, body).body(), Map.class);
        Assertions.assertEquals(true, dup.get("duplicate"));
        Assertions.assertEquals(100.0, ((Map<String, Object>) dup.get("stats")).get("coins"));

        HttpResponse<String> poor = send("POST", "/lobby/profile/spend", admin,
                "{\"playerUuid\":\"" + UUID2 + "\",\"amount\":500,\"ownedAdd\":[\"HAT\"]}");
        Assertions.assertEquals(409, poor.statusCode());
        Map<String, Object> poorBody = GSON.fromJson(poor.body(), Map.class);
        Assertions.assertEquals("insufficient_coins", poorBody.get("error"));
        Assertions.assertEquals(100.0, poorBody.get("coins"));

        HttpResponse<String> owned = send("POST", "/lobby/profile/spend", admin,
                "{\"playerUuid\":\"" + UUID2 + "\",\"amount\":1,\"ownedAdd\":[\"PET_DOG\"]}");
        Assertions.assertEquals(409, owned.statusCode());
        Assertions.assertEquals("already_owned", GSON.fromJson(owned.body(), Map.class).get("error"));

        HttpResponse<String> ok = send("POST", "/lobby/profile/spend", admin,
                "{\"playerUuid\":\"" + UUID2 + "\",\"amount\":40,\"ownedAdd\":[\"HAT\"]}");
        Assertions.assertEquals(200, ok.statusCode());
        Assertions.assertEquals(60.0, ((Map<String, Object>) GSON.fromJson(ok.body(), Map.class).get("stats")).get("coins"));

        Map<String, Object> lb = GSON.fromJson(send("GET", "/lobby/leaderboard?metric=coins&limit=5&order=desc", viewer, null).body(), Map.class);
        Assertions.assertEquals("coins", lb.get("metric"));
        List<Map<String, Object>> entries = (List<Map<String, Object>>) lb.get("entries");
        Assertions.assertFalse(entries.isEmpty());
        Assertions.assertEquals(1.0, entries.get(0).get("rank"));
        Assertions.assertEquals(UUID2, entries.get(0).get("playerUuid"));

        Map<String, Object> rank = GSON.fromJson(send("GET", "/lobby/leaderboard/rank?metric=coins&playerUuid=" + UUID2, viewer, null).body(), Map.class);
        Assertions.assertEquals(1.0, rank.get("rank"));
        Assertions.assertEquals(60.0, rank.get("value"));
    }

    @Test
    void invalidInputGives400() throws Exception {
        Assertions.assertEquals(400, send("GET", "/lobby/profile?playerUuid=nope", viewer, null).statusCode());
        Assertions.assertEquals(400, send("GET", "/lobby/profile", viewer, null).statusCode());
        Assertions.assertEquals(400, send("GET", "/lobby/leaderboard?metric=BAD!", viewer, null).statusCode());
        Assertions.assertEquals(400, send("GET", "/lobby/leaderboard?metric=coins&order=sideways", viewer, null).statusCode());
        Assertions.assertEquals(400, send("GET", "/lobby/leaderboard/rank?metric=coins&playerUuid=x", viewer, null).statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/update", admin, "{").statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/update", admin, "{}").statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/update", admin,
                "{\"playerUuid\":\"" + UUID1 + "\",\"add\":{\"Bad Key\":1}}").statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/update", admin,
                "{\"playerUuid\":\"" + UUID1 + "\",\"add\":{\"coins\":1.5}}").statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/spend", admin,
                "{\"playerUuid\":\"" + UUID1 + "\",\"amount\":-1}").statusCode());
        Assertions.assertEquals(400, send("POST", "/lobby/profile/spend", admin, "{\"playerUuid\":\"" + UUID1 + "\"}").statusCode());

        HttpResponse<String> err = send("GET", "/lobby/profile?playerUuid=nope", viewer, null);
        Map<?, ?> errBody = GSON.fromJson(err.body(), Map.class);
        Assertions.assertEquals(false, errBody.get("success"));
        Assertions.assertFalse(err.body().contains("at de.kallifabio"), "keine Stacktraces");
    }

    @Test
    @SuppressWarnings("unchecked")
    void networkPlayersWorksWithoutMasterAndAggregatesServers() throws Exception {
        Map<String, Object> m = GSON.fromJson(send("GET", "/network/players", viewer, null).body(), Map.class);
        Assertions.assertEquals(0.0, m.get("online"));
        Assertions.assertTrue(m.containsKey("servers") && m.containsKey("groups") && m.containsKey("proxies"));

        ServerInstance l1 = new ServerInstance("Lobby-1", "Lobby", "w", 512);
        l1.playerCount = 12;
        ServerInstance l2 = new ServerInstance("Lobby-2", "Lobby", "w", 512);
        l2.playerCount = 3;
        ServerInstance bw = new ServerInstance("BedWars-1", "BedWars", "w", 512);
        bw.playerCount = 5;
        ServerInstance proxy = new ServerInstance("Proxy-1", "Proxy", "w", 512);
        proxy.playerCount = 20;
        Map<String, Object> agg = LobbyProfileApi.buildNetworkPlayers(List.of(l1, l2, bw, proxy), 1L);
        Assertions.assertEquals(20L, agg.get("online"));
        Assertions.assertEquals(15, ((Map<String, Integer>) agg.get("groups")).get("Lobby"));
        Assertions.assertEquals(12, ((Map<String, Integer>) agg.get("servers")).get("Lobby-1"));
        Assertions.assertEquals(List.of("Proxy-1"), agg.get("proxies"));
    }

    private static HttpResponse<String> send(String method, String path, String key, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(5)).header("X-API-Key", key);
        if ("POST".equals(method)) {
            b.header("Content-Type", "application/json");
            b.POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        } else {
            b.GET();
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void waitReady() throws Exception {
        for (int i = 0; i < 40; i++) {
            try {
                HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                // erneut versuchen
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Server nicht erreichbar");
    }
}

package de.kallifabio.cloud.data;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.kallifabio.cloud.data.LobbyProfileStore.DocWrite;
import de.kallifabio.cloud.data.LobbyProfileStore.Profile;
import de.kallifabio.cloud.data.LobbyProfileStore.SpendResult;
import de.kallifabio.cloud.data.LobbyProfileStore.SpendStatus;
import de.kallifabio.cloud.data.LobbyProfileStore.UpdateRequest;
import de.kallifabio.cloud.data.LobbyProfileStore.UpdateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class LobbyProfileStoreTest {

    @TempDir
    Path tmp;

    private HikariDataSource ds;
    private LobbyProfileStore store;

    private static final String P1 = "11111111-1111-1111-1111-111111111111";
    private static final String P2 = "22222222-2222-2222-2222-222222222222";
    private static final String P3 = "33333333-3333-3333-3333-333333333333";
    private static final String P4 = "44444444-4444-4444-4444-444444444444";

    @BeforeEach
    void setUp() throws Exception {
        // Mit -Dcloud.test.mysql.url laufen dieselben Tests gegen echtes MySQL (Tabellen werden dabei neu angelegt).
        String mysqlUrl = System.getProperty("cloud.test.mysql.url", "");
        boolean mysql = mysqlUrl.startsWith("jdbc:mysql:");
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(mysql ? mysqlUrl : "jdbc:sqlite:" + tmp.resolve("lobby.db").toString().replace("\\", "/"));
        if (mysql) {
            hc.setUsername(System.getProperty("cloud.test.mysql.user", "root"));
            hc.setPassword(System.getProperty("cloud.test.mysql.password", ""));
        }
        hc.setMaximumPoolSize(10);
        ds = new HikariDataSource(hc);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            if (mysql) {
                for (String table : new String[]{"lobby_player", "lobby_stat", "lobby_doc", "lobby_request"}) {
                    s.executeUpdate("DROP TABLE IF EXISTS " + table);
                }
            }
            LobbyProfileStore.createTables(s, mysql);
        }
        store = new LobbyProfileStore(ds, mysql);
    }

    @AfterEach
    void tearDown() {
        ds.close();
    }

    private static Map<String, Long> m(Object... kv) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], ((Number) kv[i + 1]).longValue());
        }
        return map;
    }

    private static UpdateRequest req(String uuid, String requestId, Map<String, Long> add, Map<String, Long> max,
                                     Map<String, Long> min, Map<String, Long> set, List<String> owned,
                                     Map<String, DocWrite> docs) {
        return new UpdateRequest(uuid, "Name-" + uuid.charAt(0), requestId, add, max, min, set, owned, docs);
    }

    private UpdateResult add(String uuid, Object... kv) throws Exception {
        return store.update(req(uuid, null, m(kv), null, null, null, null, null));
    }

    @Test
    void unknownPlayerHasNoProfile() throws Exception {
        Profile p = store.getProfile(P1);
        Assertions.assertFalse(p.exists());
        Assertions.assertTrue(p.stats().isEmpty());
        Assertions.assertTrue(p.owned().isEmpty());
        Assertions.assertTrue(p.docs().isEmpty());
        Assertions.assertEquals(P1, p.playerUuid());
    }

    @Test
    void addMaxMinSetAndOwned() throws Exception {
        UpdateResult r = store.update(req(P1, null, m("coins", 50, "xp", 10), m("cookies_total", 100),
                m("parkour_best_ms", 43210), m("k", 1), List.of("PET_DOG"), null));
        Assertions.assertTrue(r.profile().exists());
        Assertions.assertFalse(r.duplicate());
        Assertions.assertEquals(50L, r.profile().stats().get("coins"));
        Assertions.assertEquals(100L, r.profile().stats().get("cookies_total"));
        Assertions.assertEquals(43210L, r.profile().stats().get("parkour_best_ms"));
        Assertions.assertEquals(List.of("PET_DOG"), r.profile().owned());
        Assertions.assertEquals("Name-1", r.profile().name());

        // max setzt nur wenn groesser, min nur wenn kleiner, add ist ein Delta, set ueberschreibt
        r = store.update(req(P1, null, m("coins", 25), m("cookies_total", 50), m("parkour_best_ms", 50000),
                m("k", 9), List.of("PET_DOG", "HAT_RED"), null));
        Assertions.assertEquals(75L, r.profile().stats().get("coins"));
        Assertions.assertEquals(100L, r.profile().stats().get("cookies_total"));
        Assertions.assertEquals(43210L, r.profile().stats().get("parkour_best_ms"));
        Assertions.assertEquals(9L, r.profile().stats().get("k"));
        Assertions.assertEquals(List.of("PET_DOG", "HAT_RED"), r.profile().owned());

        r = store.update(req(P1, null, null, m("cookies_total", 500), m("parkour_best_ms", 40000), null, null, null));
        Assertions.assertEquals(500L, r.profile().stats().get("cookies_total"));
        Assertions.assertEquals(40000L, r.profile().stats().get("parkour_best_ms"));
    }

    @Test
    void minTreatsMissingValueAsInfinity() throws Exception {
        UpdateResult r = store.update(req(P1, null, null, null, m("best", 99999), null, null, null));
        Assertions.assertEquals(99999L, r.profile().stats().get("best"));
    }

    @Test
    void addClampsAtZeroAndOverflow() throws Exception {
        add(P1, "coins", 10);
        Assertions.assertEquals(0L, add(P1, "coins", -50).profile().stats().get("coins"));
        Assertions.assertEquals(0L, add(P2, "coins", -5).profile().stats().get("coins"));
        add(P1, "big", Long.MAX_VALUE - 1);
        Assertions.assertEquals(Long.MAX_VALUE, add(P1, "big", 100).profile().stats().get("big"));
    }

    @Test
    void docsCompareAndSet() throws Exception {
        UpdateResult r = store.update(req(P1, null, null, null, null, null, null,
                Map.of("cookies", new DocWrite(0, "{\"a\":1}"))));
        Assertions.assertTrue(r.conflicts().isEmpty());
        Assertions.assertEquals(1L, r.profile().docs().get("cookies").version());

        r = store.update(req(P1, null, m("coins", 5), null, null, null, null,
                Map.of("cookies", new DocWrite(0, "{\"stale\":true}"))));
        Assertions.assertEquals(List.of("cookies"), r.conflicts());
        Assertions.assertEquals("{\"a\":1}", r.profile().docs().get("cookies").json());
        Assertions.assertEquals(5L, r.profile().stats().get("coins"), "Rest wird trotz Konflikt angewandt");

        r = store.update(req(P1, null, null, null, null, null, null,
                Map.of("cookies", new DocWrite(1, "{\"a\":2}"))));
        Assertions.assertTrue(r.conflicts().isEmpty());
        Assertions.assertEquals(2L, r.profile().docs().get("cookies").version());
    }

    @Test
    void idempotencyDoesNotApplyTwice() throws Exception {
        String rid = UUID.randomUUID().toString();
        UpdateResult first = store.update(req(P1, rid, m("coins", 10), null, null, null, List.of("A"), null));
        Assertions.assertFalse(first.duplicate());
        UpdateResult second = store.update(req(P1, rid, m("coins", 10), null, null, null, List.of("B"), null));
        Assertions.assertTrue(second.duplicate());
        Assertions.assertEquals(10L, second.profile().stats().get("coins"));
        Assertions.assertEquals(List.of("A"), second.profile().owned());
    }

    @Test
    void idempotencyCleanupForgetsOldRequests() throws Exception {
        String rid = "req-1";
        store.update(req(P1, rid, m("coins", 10), null, null, null, null, null));
        Assertions.assertEquals(1, store.cleanupRequestsOlderThan(System.currentTimeMillis() + 1000));
        UpdateResult again = store.update(req(P1, rid, m("coins", 10), null, null, null, null, null));
        Assertions.assertFalse(again.duplicate());
        Assertions.assertEquals(20L, again.profile().stats().get("coins"));
    }

    @Test
    void validationRejectsBadInput() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> add("not-a-uuid", "coins", 1));
        Assertions.assertThrows(IllegalArgumentException.class, () -> add(P1, "Bad Key", 1));
        Assertions.assertThrows(IllegalArgumentException.class, () -> store.update(req(P1, null, null, null, null, null,
                List.of("bad entry!"), null)));
        Assertions.assertThrows(IllegalArgumentException.class, () -> store.update(new UpdateRequest(P1, "x".repeat(33),
                null, null, null, null, null, null, null)));
        Assertions.assertThrows(IllegalArgumentException.class, () -> store.update(req(P1, null, null, null, null, null, null,
                Map.of("d", new DocWrite(0, "x".repeat(65_537))))));
        Assertions.assertThrows(IllegalArgumentException.class, () -> store.leaderboard("BAD", 10, true));
    }

    @Test
    void statLimitIsEnforcedAndRolledBack() throws Exception {
        Map<String, Long> many = new LinkedHashMap<>();
        for (int i = 0; i < 64; i++) {
            many.put("s" + i, 1L);
        }
        store.update(req(P1, null, many, null, null, null, null, null));
        Assertions.assertThrows(IllegalArgumentException.class, () -> add(P1, "one_too_many", 1));
        Assertions.assertEquals(64, store.getProfile(P1).stats().size());
        Assertions.assertEquals(64, add(P1, "s0", 63).profile().stats().size());
        Assertions.assertEquals(64L, store.getProfile(P1).stats().get("s0"));
    }

    @Test
    void docCountLimitIsEnforced() throws Exception {
        Map<String, DocWrite> docs = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            docs.put("d" + i, new DocWrite(0, "{}"));
        }
        store.update(req(P1, null, null, null, null, null, null, docs));
        Assertions.assertThrows(IllegalArgumentException.class, () -> store.update(req(P1, null, null, null, null, null, null,
                Map.of("d9", new DocWrite(0, "{}")))));
        Assertions.assertEquals(8, store.getProfile(P1).docs().size());
    }

    @Test
    void spendWorksAndReportsInsufficientAndAlreadyOwned() throws Exception {
        add(P1, "coins", 100);
        SpendResult ok = store.spend(P1, "Alice", 30, List.of("PET_DOG"), "r1");
        Assertions.assertEquals(SpendStatus.OK, ok.status());
        Assertions.assertEquals(70L, ok.profile().stats().get("coins"));
        Assertions.assertEquals(List.of("PET_DOG"), ok.profile().owned());

        SpendResult dup = store.spend(P1, "Alice", 30, List.of("PET_DOG"), "r1");
        Assertions.assertEquals(SpendStatus.OK, dup.status());
        Assertions.assertTrue(dup.duplicate());
        Assertions.assertEquals(70L, dup.profile().stats().get("coins"));

        SpendResult owned = store.spend(P1, "Alice", 10, List.of("PET_DOG"), "r2");
        Assertions.assertEquals(SpendStatus.ALREADY_OWNED, owned.status());
        Assertions.assertEquals(70L, store.getProfile(P1).stats().get("coins"));

        SpendResult poor = store.spend(P1, "Alice", 71, List.of("HAT"), "r3");
        Assertions.assertEquals(SpendStatus.INSUFFICIENT_COINS, poor.status());
        Assertions.assertEquals(70L, poor.coins());
        Assertions.assertFalse(store.getProfile(P1).owned().contains("HAT"));

        // ein gescheiterter Versuch verbraucht die requestId nicht
        SpendResult retry = store.spend(P1, "Alice", 70, List.of("HAT"), "r3");
        Assertions.assertEquals(SpendStatus.OK, retry.status());
        Assertions.assertEquals(0L, retry.profile().stats().get("coins"));

        Assertions.assertThrows(IllegalArgumentException.class, () -> store.spend(P1, null, -1, List.of(), null));
        Assertions.assertEquals(SpendStatus.INSUFFICIENT_COINS, store.spend(P3, null, 1, List.of(), null).status());
        Assertions.assertFalse(store.getProfile(P3).exists(), "gescheiterter Spend legt keinen Spieler an");
    }

    @Test
    void leaderboardOrderTiesAndRank() throws Exception {
        store.update(new UpdateRequest(P1, "bob", null, m("pts", 50), null, null, null, null, null));
        store.update(new UpdateRequest(P2, "Alice", null, m("pts", 50), null, null, null, null, null));
        store.update(new UpdateRequest(P3, "carol", null, m("pts", 70), null, null, null, null, null));
        store.update(new UpdateRequest(P4, "dave", null, m("other", 1), null, null, null, null, null));

        var desc = store.leaderboard("pts", 10, true);
        Assertions.assertEquals(3, desc.size());
        Assertions.assertEquals("carol", desc.get(0).name());
        Assertions.assertEquals("Alice", desc.get(1).name(), "Gleichstand stabil nach Name (case-insensitive)");
        Assertions.assertEquals("bob", desc.get(2).name());
        Assertions.assertEquals(3, desc.get(2).rank());

        var asc = store.leaderboard("pts", 2, false);
        Assertions.assertEquals(2, asc.size());
        Assertions.assertEquals("Alice", asc.get(0).name());
        Assertions.assertEquals("bob", asc.get(1).name());

        Assertions.assertEquals(1L, store.rank("pts", P3, true).rank());
        Assertions.assertEquals(2L, store.rank("pts", P2, true).rank());
        Assertions.assertEquals(3L, store.rank("pts", P1, true).rank());
        Assertions.assertEquals(70L, store.rank("pts", P3, true).value());
        Assertions.assertEquals(3L, store.rank("pts", P3, false).rank());
        Assertions.assertEquals(0L, store.rank("pts", P4, true).rank());
        Assertions.assertEquals(0L, store.rank("pts", P4, true).value());
        Assertions.assertTrue(store.leaderboard("nothing", 10, true).isEmpty());
    }

    @Test
    void parallelAddsSumUpCorrectly() throws Exception {
        int threads = 16;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                for (int i = 0; i < perThread; i++) {
                    add(P1, "coins", 2);
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();
        Assertions.assertEquals((long) threads * perThread * 2, store.getProfile(P1).stats().get("coins"));
    }

    @Test
    void parallelSpendsNeverOverdraw() throws Exception {
        add(P1, "coins", 100);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<SpendStatus>> futures = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            futures.add(pool.submit(() -> store.spend(P1, null, 10, List.of(), null).status()));
        }
        int ok = 0;
        for (Future<SpendStatus> f : futures) {
            if (f.get(60, TimeUnit.SECONDS) == SpendStatus.OK) {
                ok++;
            }
        }
        pool.shutdown();
        Assertions.assertEquals(10, ok);
        Assertions.assertEquals(0L, store.getProfile(P1).stats().get("coins"));
    }
}

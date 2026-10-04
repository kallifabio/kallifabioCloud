package de.kallifabio.cloud.api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpExchange;
import de.kallifabio.cloud.data.LobbyProfileStore;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.ServerInstance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * Lobby-REST-Endpunkte (Spielerprofil, Bestenlisten, Netzwerk-Spielerzahl) unter /api/v1.
 * <p>
 * Auth, Rate-Limit, Rollen (GET = VIEWER, POST = ADMIN), CORS und Fehlerformat bleiben komplett bei
 * {@link CloudHttpServer}; diese Klasse bekommt sie ueber {@link Host} und ist nur fuer die Logik zustaendig.
 * Validierungsfehler werden als {@link IllegalArgumentException} geworfen und vom zentralen
 * {@code registerContext}-Wrapper zu 400 BAD_REQUEST; Stacktraces gelangen nie nach aussen.
 */
final class LobbyProfileApi {

    /** Schnittstelle zu den (privaten) Mechanismen des CloudHttpServer. */
    interface Host {
        /** Rate-Limit + API-Key + Rolle pruefen. Bei false hat der Host die Fehlerattribute gesetzt. */
        boolean authenticate(HttpExchange exchange);

        /** Standardantwort (Fehler >= 400 werden im Standard-Fehlerformat normalisiert). */
        void send(HttpExchange exchange, int status, Object body) throws IOException;

        /** Antwort ohne Fehler-Normalisierung (fuer die 409-Antworten des Vertrags). */
        void sendRaw(HttpExchange exchange, int status, Object body) throws IOException;

        String requestId(HttpExchange exchange);
    }

    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    private final Host host;
    private final Supplier<LobbyProfileStore> storeSupplier;
    private final Supplier<Map<String, ServerInstance>> serversSupplier;

    LobbyProfileApi(Host host, Supplier<LobbyProfileStore> storeSupplier,
                    Supplier<Map<String, ServerInstance>> serversSupplier) {
        this.host = host;
        this.storeSupplier = storeSupplier;
        this.serversSupplier = serversSupplier;
    }

    // ------------------------------------------------------------------ Handler

    void handleProfile(HttpExchange ex) throws IOException {
        if (!preflight(ex, "GET")) {
            return;
        }
        LobbyProfileStore store = requireStore(ex);
        if (store == null) {
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String uuid = LobbyProfileStore.normalizeUuid(q.get("playerUuid"));
        try {
            host.send(ex, 200, profileToMap(store.getProfile(uuid)));
        } catch (SQLException e) {
            storeFailure(ex, e);
        }
    }

    void handleUpdate(HttpExchange ex) throws IOException {
        if (!preflight(ex, "POST")) {
            return;
        }
        LobbyProfileStore store = requireStore(ex);
        if (store == null) {
            return;
        }
        JsonObject body = readBody(ex);
        LobbyProfileStore.UpdateRequest req = new LobbyProfileStore.UpdateRequest(
                requiredString(body, "playerUuid"),
                optionalString(body, "name"),
                optionalString(body, "requestId"),
                longMap(body, "add"), longMap(body, "max"), longMap(body, "min"), longMap(body, "set"),
                stringList(body, "ownedAdd"),
                docMap(body, "docs"));
        try {
            LobbyProfileStore.UpdateResult result = store.update(req);
            Map<String, Object> out = profileToMap(result.profile());
            out.put("conflicts", result.conflicts());
            out.put("duplicate", result.duplicate());
            host.send(ex, 200, out);
        } catch (SQLException e) {
            storeFailure(ex, e);
        }
    }

    void handleSpend(HttpExchange ex) throws IOException {
        if (!preflight(ex, "POST")) {
            return;
        }
        LobbyProfileStore store = requireStore(ex);
        if (store == null) {
            return;
        }
        JsonObject body = readBody(ex);
        String uuid = requiredString(body, "playerUuid");
        JsonElement amountEl = body.get("amount");
        if (amountEl == null || amountEl.isJsonNull()) {
            throw new IllegalArgumentException("amount is required");
        }
        long amount = toLong(amountEl, "amount");
        if (amount < 0) {
            throw new IllegalArgumentException("amount must be >= 0");
        }
        try {
            LobbyProfileStore.SpendResult r = store.spend(uuid, optionalString(body, "name"), amount,
                    stringList(body, "ownedAdd"), optionalString(body, "requestId"));
            switch (r.status()) {
                case OK -> {
                    Map<String, Object> out = profileToMap(r.profile());
                    out.put("duplicate", r.duplicate());
                    host.send(ex, 200, out);
                }
                case INSUFFICIENT_COINS -> host.sendRaw(ex, 409, conflictBody(ex, "insufficient_coins", r.coins()));
                case ALREADY_OWNED -> host.sendRaw(ex, 409, conflictBody(ex, "already_owned", null));
            }
        } catch (SQLException e) {
            storeFailure(ex, e);
        }
    }

    void handleLeaderboard(HttpExchange ex) throws IOException {
        if (!preflight(ex, "GET")) {
            return;
        }
        LobbyProfileStore store = requireStore(ex);
        if (store == null) {
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String metric = q.get("metric");
        if (!LobbyProfileStore.isValidMetric(metric)) {
            throw new IllegalArgumentException("metric must match ^[a-z0-9_]{1,32}$");
        }
        boolean desc = parseOrder(q.get("order"));
        int limit = 10;
        String rawLimit = q.get("limit");
        if (rawLimit != null && !rawLimit.isBlank()) {
            try {
                limit = Integer.parseInt(rawLimit.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("limit must be an integer");
            }
            limit = Math.max(1, Math.min(LobbyProfileStore.MAX_LEADERBOARD_LIMIT, limit));
        }
        try {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (LobbyProfileStore.LeaderboardEntry e : store.leaderboard(metric, limit, desc)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rank", e.rank());
                m.put("playerUuid", e.playerUuid());
                m.put("name", e.name());
                m.put("value", e.value());
                entries.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("metric", metric);
            out.put("order", desc ? "desc" : "asc");
            out.put("entries", entries);
            out.put("updatedAt", System.currentTimeMillis());
            host.send(ex, 200, out);
        } catch (SQLException e) {
            storeFailure(ex, e);
        }
    }

    void handleRank(HttpExchange ex) throws IOException {
        if (!preflight(ex, "GET")) {
            return;
        }
        LobbyProfileStore store = requireStore(ex);
        if (store == null) {
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String metric = q.get("metric");
        if (!LobbyProfileStore.isValidMetric(metric)) {
            throw new IllegalArgumentException("metric must match ^[a-z0-9_]{1,32}$");
        }
        String uuid = LobbyProfileStore.normalizeUuid(q.get("playerUuid"));
        boolean desc = parseOrder(q.get("order"));
        try {
            LobbyProfileStore.RankResult r = store.rank(metric, uuid, desc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("rank", r.rank());
            out.put("value", r.value());
            host.send(ex, 200, out);
        } catch (SQLException e) {
            storeFailure(ex, e);
        }
    }

    void handleNetworkPlayers(HttpExchange ex) throws IOException {
        if (!preflight(ex, "GET")) {
            return;
        }
        Map<String, ServerInstance> servers = serversSupplier.get();
        host.send(ex, 200, buildNetworkPlayers(servers == null ? List.of() : servers.values(), System.currentTimeMillis()));
    }

    /**
     * Netzwerk-Spielerzahl.
     * <p>
     * QUELLE: die von den Servern selbst gemeldeten Spielerzahlen ({@code ServerInstance.playerCount}) aller
     * NICHT-Proxy-Server. Der PlayerSessionManager wird bewusst NICHT genutzt: Sessions entstehen nur bei
     * Join-/Transfer-Anfragen und werden nur bei Server-Stopp oder nach 6h TTL geleert (es gibt kein
     * Quit-Event), sie wuerden "online" also deutlich ueberzaehlen. Gemeldete Zahlen sind live und ein
     * Spieler ist immer auf genau einem Backend-Server, d.h. die Summe zaehlt jeden Spieler einmal.
     * Meldet kein Backend-Server Spieler, wird ersatzweise die hoechste gemeldete Proxy-Zahl verwendet.
     */
    static Map<String, Object> buildNetworkPlayers(Collection<ServerInstance> all, long now) {
        Map<String, Integer> servers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, Integer> groups = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<String> proxies = new ArrayList<>();
        int proxyMax = 0;
        long backendSum = 0;
        for (ServerInstance s : all) {
            if (s == null || s.serverName == null) {
                continue;
            }
            int count = Math.max(0, s.playerCount);
            if (isProxy(s)) {
                proxies.add(s.serverName);
                proxyMax = Math.max(proxyMax, count);
                continue;
            }
            servers.put(s.serverName, count);
            String group = s.groupName == null || s.groupName.isBlank() ? "unknown" : s.groupName;
            groups.merge(group, count, Integer::sum);
            backendSum += count;
        }
        proxies.sort(String.CASE_INSENSITIVE_ORDER);
        long online = backendSum > 0 ? backendSum : proxyMax;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("online", online);
        out.put("servers", new LinkedHashMap<>(servers));
        out.put("groups", new LinkedHashMap<>(groups));
        out.put("proxies", proxies);
        out.put("timestamp", now);
        return out;
    }

    private static boolean isProxy(ServerInstance server) {
        String group = server.groupName == null ? "" : server.groupName.toLowerCase(Locale.ROOT);
        String name = server.serverName == null ? "" : server.serverName.toLowerCase(Locale.ROOT);
        return group.contains("proxy") || name.startsWith("proxy");
    }

    // ------------------------------------------------------------------ Helfer

    private boolean preflight(HttpExchange ex, String method) throws IOException {
        if (!host.authenticate(ex)) {
            host.send(ex, 401, Map.of("error", "Unauthorized"));
            return false;
        }
        if (!method.equalsIgnoreCase(ex.getRequestMethod())) {
            host.send(ex, 405, Map.of("error", "Method not allowed"));
            return false;
        }
        return true;
    }

    private LobbyProfileStore requireStore(HttpExchange ex) throws IOException {
        LobbyProfileStore store = storeSupplier.get();
        if (store == null) {
            host.send(ex, 503, Map.of("code", "LOBBY_STORE_UNAVAILABLE",
                    "error", "Lobby player data requires the SQLite or MySQL database backend."));
        }
        return store;
    }

    private void storeFailure(HttpExchange ex, SQLException e) throws IOException {
        CentralLogger.error("API", "Lobby store failure requestId=" + host.requestId(ex), e);
        host.send(ex, 500, Map.of("code", "INTERNAL_ERROR",
                "error", "Lobby data operation failed. Check central logs with requestId=" + host.requestId(ex)));
    }

    private Map<String, Object> conflictBody(HttpExchange ex, String error, Long coins) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("error", error);
        if (coins != null) {
            m.put("coins", coins);
        }
        m.put("code", error.toUpperCase(Locale.ROOT));
        m.put("requestId", host.requestId(ex));
        return m;
    }

    private static boolean parseOrder(String raw) {
        if (raw == null || raw.isBlank() || "desc".equalsIgnoreCase(raw.trim())) {
            return true;
        }
        if ("asc".equalsIgnoreCase(raw.trim())) {
            return false;
        }
        throw new IllegalArgumentException("order must be 'asc' or 'desc'");
    }

    static Map<String, Object> profileToMap(LobbyProfileStore.Profile p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("exists", p.exists());
        m.put("playerUuid", p.playerUuid());
        m.put("name", p.name());
        m.put("stats", p.stats());
        m.put("owned", p.owned());
        Map<String, Object> docs = new LinkedHashMap<>();
        p.docs().forEach((k, d) -> {
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("version", d.version());
            dm.put("json", d.json());
            docs.put(k, dm);
        });
        m.put("docs", docs);
        m.put("updatedAt", p.updatedAt());
        return m;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            String[] parts = pair.split("=", 2);
            try {
                params.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                        parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("malformed query string");
            }
        }
        return params;
    }

    private static JsonObject readBody(HttpExchange ex) throws IOException {
        byte[] bytes;
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_BODY_BYTES) {
                    throw new IllegalArgumentException("Request body too large");
                }
            }
            bytes = buf.toByteArray();
        }
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("JSON body is required");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSON body");
        }
        if (!parsed.isJsonObject()) {
            throw new IllegalArgumentException("JSON body must be an object.");
        }
        return parsed.getAsJsonObject();
    }

    private static String requiredString(JsonObject o, String key) {
        String v = optionalString(o, key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(key + " is required");
        }
        return v;
    }

    private static String optionalString(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return e.getAsString();
    }

    /** Ganzzahl aus JSON; Werte ausserhalb des long-Bereichs werden geklemmt (kein Ueberlauf). */
    static long toLong(JsonElement e, String label) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(label + " must be an integer number");
        }
        BigDecimal d;
        try {
            d = e.getAsBigDecimal();
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be an integer number");
        }
        if (d.signum() != 0 && d.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException(label + " must be an integer number");
        }
        BigDecimal max = BigDecimal.valueOf(Long.MAX_VALUE);
        BigDecimal min = BigDecimal.valueOf(Long.MIN_VALUE);
        if (d.compareTo(max) >= 0) {
            return Long.MAX_VALUE;
        }
        if (d.compareTo(min) <= 0) {
            return Long.MIN_VALUE;
        }
        return d.toBigInteger().longValueExact();
    }

    private static Map<String, Long> longMap(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (!e.isJsonObject()) {
            throw new IllegalArgumentException(key + " must be an object");
        }
        Map<String, Long> m = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            m.put(en.getKey(), toLong(en.getValue(), key + "." + en.getKey()));
        }
        return m;
    }

    private static List<String> stringList(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            return List.of();
        }
        if (!e.isJsonArray()) {
            throw new IllegalArgumentException(key + " must be an array");
        }
        List<String> out = new ArrayList<>();
        for (JsonElement item : e.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !((JsonPrimitive) item).isString()) {
                throw new IllegalArgumentException(key + " must contain strings only");
            }
            out.add(item.getAsString());
        }
        return out;
    }

    private static Map<String, LobbyProfileStore.DocWrite> docMap(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (!e.isJsonObject()) {
            throw new IllegalArgumentException(key + " must be an object");
        }
        Map<String, LobbyProfileStore.DocWrite> m = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            if (!en.getValue().isJsonObject()) {
                throw new IllegalArgumentException("docs." + en.getKey() + " must be an object");
            }
            JsonObject d = en.getValue().getAsJsonObject();
            JsonElement base = d.get("baseVersion");
            long baseVersion = base == null || base.isJsonNull() ? 0L : toLong(base, "docs." + en.getKey() + ".baseVersion");
            String json = optionalString(d, "json");
            if (json == null) {
                throw new IllegalArgumentException("docs." + en.getKey() + ".json is required");
            }
            m.put(en.getKey(), new LobbyProfileStore.DocWrite(baseVersion, json));
        }
        return m;
    }
}

package de.kallifabio.cloud.data;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import javax.sql.DataSource;
import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Cloudweiter Spielerdaten-Speicher fuer Lobby-Server (Coins, XP, Besitz, Zahlenstatistiken, Dokumente).
 * <p>
 * Alle schreibenden Operationen laufen in EINER Transaktion und zusaetzlich unter einem Prozess-Lock
 * (SQLite: ein globales Lock, da SQLite nur einen Schreiber erlaubt; MySQL: Lock je Spieler-Stripe plus
 * {@code SELECT ... FOR UPDATE} auf der Spielerzeile). Idempotenz ueber die Tabelle {@code lobby_request}.
 * Die Klasse kennt nur eine {@link DataSource}, daher ist sie ohne ConfigManager testbar.
 */
public final class LobbyProfileStore {

    public static final int MAX_STATS_PER_PLAYER = 64;
    public static final int MAX_DOCS_PER_PLAYER = 8;
    public static final int MAX_DOC_CHARS = 65_536;
    public static final int MAX_OWNED = 2000;
    public static final int MAX_NAME = 32;
    public static final int MAX_LEADERBOARD_LIMIT = 100;
    public static final long REQUEST_TTL_MS = 24L * 60 * 60 * 1000;

    private static final Pattern METRIC = Pattern.compile("^[a-z0-9_]{1,32}$");
    private static final Pattern DOC_KEY = Pattern.compile("^[A-Za-z0-9_.-]{1,32}$");
    private static final Pattern OWNED = Pattern.compile("^[A-Za-z0-9_:.-]{1,64}$");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final Pattern UUID_DASHED = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern UUID_PLAIN = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final Type STRING_LIST = new TypeToken<List<String>>() { }.getType();
    private static final long CLEANUP_INTERVAL_MS = 10L * 60 * 1000;
    private static final int STRIPES = 64;

    private final DataSource dataSource;
    private final boolean mysql;
    private final Gson gson = new Gson();
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];
    private volatile long lastCleanupAt = 0L;

    public LobbyProfileStore(DataSource dataSource, boolean mysql) {
        this.dataSource = dataSource;
        this.mysql = mysql;
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    // ------------------------------------------------------------------ Datentypen

    public record Doc(long version, String json) { }

    public record Profile(boolean exists, String playerUuid, String name, Map<String, Long> stats,
                          List<String> owned, Map<String, Doc> docs, long updatedAt) { }

    public record DocWrite(long baseVersion, String json) { }

    public record UpdateRequest(String playerUuid, String name, String requestId,
                                Map<String, Long> add, Map<String, Long> max, Map<String, Long> min,
                                Map<String, Long> set, List<String> ownedAdd, Map<String, DocWrite> docs) { }

    public record UpdateResult(Profile profile, List<String> conflicts, boolean duplicate) { }

    public enum SpendStatus { OK, INSUFFICIENT_COINS, ALREADY_OWNED }

    public record SpendResult(SpendStatus status, Profile profile, long coins, boolean duplicate) { }

    public record LeaderboardEntry(int rank, String playerUuid, String name, long value) { }

    public record RankResult(long rank, long value) { }

    // ------------------------------------------------------------------ Schema

    /** Legt die Lobby-Tabellen an (SQLite- und MySQL-Dialekt). */
    public static void createTables(Statement s, boolean mysql) throws SQLException {
        if (mysql) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_player (" +
                    "uuid VARCHAR(36) NOT NULL PRIMARY KEY," +
                    "name VARCHAR(64) NOT NULL," +
                    "updated_at BIGINT NOT NULL," +
                    "owned_json LONGTEXT NOT NULL" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_stat (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "metric VARCHAR(32) NOT NULL," +
                    "stat_value BIGINT NOT NULL," +
                    "PRIMARY KEY (uuid, metric)," +
                    "INDEX idx_lobby_stat_metric_value (metric, stat_value)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_doc (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "doc_key VARCHAR(32) NOT NULL," +
                    "version BIGINT NOT NULL," +
                    "json LONGTEXT NOT NULL," +
                    "PRIMARY KEY (uuid, doc_key)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_request (" +
                    "request_id VARCHAR(64) NOT NULL PRIMARY KEY," +
                    "created_at BIGINT NOT NULL," +
                    "INDEX idx_lobby_request_created (created_at)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } else {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_player (" +
                    "uuid TEXT PRIMARY KEY," +
                    "name TEXT NOT NULL DEFAULT ''," +
                    "updated_at BIGINT NOT NULL DEFAULT 0," +
                    "owned_json TEXT NOT NULL DEFAULT '[]')");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_stat (" +
                    "uuid TEXT NOT NULL," +
                    "metric TEXT NOT NULL," +
                    "stat_value BIGINT NOT NULL," +
                    "PRIMARY KEY (uuid, metric))");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_lobby_stat_metric_value ON lobby_stat(metric, stat_value)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_doc (" +
                    "uuid TEXT NOT NULL," +
                    "doc_key TEXT NOT NULL," +
                    "version BIGINT NOT NULL," +
                    "json TEXT NOT NULL," +
                    "PRIMARY KEY (uuid, doc_key))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lobby_request (" +
                    "request_id TEXT PRIMARY KEY," +
                    "created_at BIGINT NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_lobby_request_created ON lobby_request(created_at)");
        }
    }

    // ------------------------------------------------------------------ Validierung

    public static String normalizeUuid(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("playerUuid is required");
        }
        String t = raw.trim();
        if (UUID_PLAIN.matcher(t).matches()) {
            t = t.substring(0, 8) + "-" + t.substring(8, 12) + "-" + t.substring(12, 16) + "-"
                    + t.substring(16, 20) + "-" + t.substring(20);
        }
        if (!UUID_DASHED.matcher(t).matches()) {
            throw new IllegalArgumentException("playerUuid is not a valid UUID");
        }
        return t.toLowerCase(Locale.ROOT);
    }

    public static boolean isValidMetric(String metric) {
        return metric != null && METRIC.matcher(metric).matches();
    }

    private static String validateName(String name) {
        if (name == null) {
            return null;
        }
        String n = name.trim();
        if (n.isEmpty()) {
            return null;
        }
        if (n.length() > MAX_NAME) {
            throw new IllegalArgumentException("name is longer than " + MAX_NAME + " characters");
        }
        for (int i = 0; i < n.length(); i++) {
            if (Character.isISOControl(n.charAt(i))) {
                throw new IllegalArgumentException("name contains control characters");
            }
        }
        return n;
    }

    private static void validateStatMap(String label, Map<String, Long> map) {
        if (map == null) {
            return;
        }
        for (Map.Entry<String, Long> e : map.entrySet()) {
            if (!isValidMetric(e.getKey())) {
                throw new IllegalArgumentException("invalid statistic key in '" + label + "' (allowed: a-z 0-9 _, 1-32 chars)");
            }
            if (e.getValue() == null) {
                throw new IllegalArgumentException("statistic value in '" + label + "' must not be null");
            }
        }
    }

    private static List<String> validateOwned(List<String> owned) {
        if (owned == null) {
            return List.of();
        }
        if (owned.size() > MAX_OWNED) {
            throw new IllegalArgumentException("too many owned entries");
        }
        for (String o : owned) {
            if (o == null || !OWNED.matcher(o).matches()) {
                throw new IllegalArgumentException("invalid owned entry (allowed: A-Za-z0-9_:.- , 1-64 chars)");
            }
        }
        return owned;
    }

    private static String validateRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return null;
        }
        String r = requestId.trim();
        if (!REQUEST_ID.matcher(r).matches()) {
            throw new IllegalArgumentException("invalid requestId");
        }
        return r;
    }

    private static void validateDocs(Map<String, DocWrite> docs) {
        if (docs == null) {
            return;
        }
        if (docs.size() > MAX_DOCS_PER_PLAYER) {
            throw new IllegalArgumentException("too many documents (max " + MAX_DOCS_PER_PLAYER + ")");
        }
        for (Map.Entry<String, DocWrite> e : docs.entrySet()) {
            if (e.getKey() == null || !DOC_KEY.matcher(e.getKey()).matches()) {
                throw new IllegalArgumentException("invalid document key");
            }
            DocWrite w = e.getValue();
            if (w == null || w.json() == null) {
                throw new IllegalArgumentException("document json is required");
            }
            if (w.json().length() > MAX_DOC_CHARS) {
                throw new IllegalArgumentException("document json exceeds " + MAX_DOC_CHARS + " characters");
            }
            if (w.baseVersion() < 0) {
                throw new IllegalArgumentException("baseVersion must be >= 0");
            }
        }
    }

    // ------------------------------------------------------------------ Lesen

    public Profile getProfile(String playerUuid) throws SQLException {
        String uuid = normalizeUuid(playerUuid);
        try (Connection c = dataSource.getConnection()) {
            return loadProfile(c, uuid);
        }
    }

    private Profile loadProfile(Connection c, String uuid) throws SQLException {
        String name = "";
        long updatedAt = 0L;
        List<String> owned = new ArrayList<>();
        boolean exists = false;
        try (PreparedStatement ps = c.prepareStatement("SELECT name, updated_at, owned_json FROM lobby_player WHERE uuid=?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    exists = true;
                    name = rs.getString(1) == null ? "" : rs.getString(1);
                    updatedAt = rs.getLong(2);
                    owned = parseOwned(rs.getString(3));
                }
            }
        }
        Map<String, Long> stats = new LinkedHashMap<>();
        Map<String, Doc> docs = new LinkedHashMap<>();
        if (exists) {
            stats = loadStats(c, uuid);
            try (PreparedStatement ps = c.prepareStatement("SELECT doc_key, version, json FROM lobby_doc WHERE uuid=? ORDER BY doc_key")) {
                ps.setString(1, uuid);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        docs.put(rs.getString(1), new Doc(rs.getLong(2), rs.getString(3)));
                    }
                }
            }
        }
        return new Profile(exists, uuid, name, stats, owned, docs, updatedAt);
    }

    private Map<String, Long> loadStats(Connection c, String uuid) throws SQLException {
        Map<String, Long> stats = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT metric, stat_value FROM lobby_stat WHERE uuid=? ORDER BY metric")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    stats.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return stats;
    }

    private List<String> parseOwned(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = gson.fromJson(json, STRING_LIST);
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // ------------------------------------------------------------------ Update

    public UpdateResult update(UpdateRequest req) throws SQLException {
        String uuid = normalizeUuid(req.playerUuid());
        String name = validateName(req.name());
        String requestId = validateRequestId(req.requestId());
        validateStatMap("add", req.add());
        validateStatMap("max", req.max());
        validateStatMap("min", req.min());
        validateStatMap("set", req.set());
        List<String> ownedAdd = validateOwned(req.ownedAdd());
        validateDocs(req.docs());

        return inTransaction(uuid, c -> {
            if (requestId != null && requestSeen(c, requestId)) {
                return new UpdateResult(loadProfile(c, uuid), List.of(), true);
            }
            long now = System.currentTimeMillis();
            PlayerRow row = lockPlayerRow(c, uuid, name, now);
            Map<String, Long> stats = loadStats(c, uuid);
            Set<String> changed = new LinkedHashSet<>();

            if (req.add() != null) {
                req.add().forEach((k, delta) -> {
                    long cur = stats.getOrDefault(k, 0L);
                    stats.put(k, clampAdd(cur, delta));
                    changed.add(k);
                });
            }
            if (req.max() != null) {
                req.max().forEach((k, v) -> {
                    Long cur = stats.get(k);
                    if (cur == null || v > cur) {
                        stats.put(k, v);
                        changed.add(k);
                    }
                });
            }
            if (req.min() != null) {
                req.min().forEach((k, v) -> {
                    Long cur = stats.get(k);
                    if (cur == null || v < cur) {
                        stats.put(k, v);
                        changed.add(k);
                    }
                });
            }
            if (req.set() != null) {
                req.set().forEach((k, v) -> {
                    stats.put(k, v);
                    changed.add(k);
                });
            }
            if (stats.size() > MAX_STATS_PER_PLAYER) {
                throw new IllegalArgumentException("too many statistics for player (max " + MAX_STATS_PER_PLAYER + ")");
            }

            boolean ownedChanged = addOwned(row.owned, ownedAdd);

            List<String> conflicts = new ArrayList<>();
            Map<String, Long> docVersions = loadDocVersions(c, uuid);
            Map<String, DocWrite> docWrites = new LinkedHashMap<>();
            if (req.docs() != null) {
                int total = docVersions.size();
                for (Map.Entry<String, DocWrite> e : req.docs().entrySet()) {
                    long cur = docVersions.getOrDefault(e.getKey(), 0L);
                    if (e.getValue().baseVersion() != cur) {
                        conflicts.add(e.getKey());
                    } else {
                        if (!docVersions.containsKey(e.getKey())) {
                            total++;
                        }
                        docWrites.put(e.getKey(), e.getValue());
                    }
                }
                if (total > MAX_DOCS_PER_PLAYER) {
                    throw new IllegalArgumentException("too many documents for player (max " + MAX_DOCS_PER_PLAYER + ")");
                }
            }

            for (String k : changed) {
                upsertStat(c, uuid, k, stats.get(k));
            }
            for (Map.Entry<String, DocWrite> e : docWrites.entrySet()) {
                upsertDoc(c, uuid, e.getKey(), docVersions.getOrDefault(e.getKey(), 0L) + 1, e.getValue().json());
            }
            writePlayerRow(c, uuid, name != null ? name : row.name, now, ownedChanged ? row.owned : null);
            if (requestId != null) {
                insertRequest(c, requestId, now);
            }
            return new UpdateResult(loadProfile(c, uuid), conflicts, false);
        });
    }

    // ------------------------------------------------------------------ Spend

    public SpendResult spend(String playerUuid, String nameIn, long amount, List<String> ownedAddIn, String requestIdIn)
            throws SQLException {
        String uuid = normalizeUuid(playerUuid);
        String name = validateName(nameIn);
        String requestId = validateRequestId(requestIdIn);
        if (amount < 0) {
            throw new IllegalArgumentException("amount must be >= 0");
        }
        List<String> ownedAdd = validateOwned(ownedAddIn);

        return inTransaction(uuid, c -> {
            if (requestId != null && requestSeen(c, requestId)) {
                Profile p = loadProfile(c, uuid);
                return new SpendResult(SpendStatus.OK, p, p.stats().getOrDefault("coins", 0L), true);
            }
            long now = System.currentTimeMillis();
            PlayerRow row = lockPlayerRow(c, uuid, name, now);
            Map<String, Long> stats = loadStats(c, uuid);
            long coins = stats.getOrDefault("coins", 0L);

            if (!ownedAdd.isEmpty() && row.owned.containsAll(ownedAdd)) {
                // Nichts wird geaendert -> die evtl. neu angelegte Spielerzeile wird per Rollback verworfen.
                c.rollback();
                return new SpendResult(SpendStatus.ALREADY_OWNED, null, coins, false);
            }
            if (coins < amount) {
                c.rollback();
                return new SpendResult(SpendStatus.INSUFFICIENT_COINS, null, coins, false);
            }
            if (!stats.containsKey("coins") && stats.size() >= MAX_STATS_PER_PLAYER) {
                throw new IllegalArgumentException("too many statistics for player (max " + MAX_STATS_PER_PLAYER + ")");
            }
            upsertStat(c, uuid, "coins", coins - amount);
            boolean ownedChanged = addOwned(row.owned, ownedAdd);
            writePlayerRow(c, uuid, name != null ? name : row.name, now, ownedChanged ? row.owned : null);
            if (requestId != null) {
                insertRequest(c, requestId, now);
            }
            Profile p = loadProfile(c, uuid);
            return new SpendResult(SpendStatus.OK, p, coins - amount, false);
        });
    }

    // ------------------------------------------------------------------ Bestenliste

    public List<LeaderboardEntry> leaderboard(String metric, int limit, boolean descending) throws SQLException {
        if (!isValidMetric(metric)) {
            throw new IllegalArgumentException("invalid metric (allowed: a-z 0-9 _, 1-32 chars)");
        }
        int lim = Math.max(1, Math.min(MAX_LEADERBOARD_LIMIT, limit));
        String sql = "SELECT s.uuid, p.name, s.stat_value FROM lobby_stat s JOIN lobby_player p ON p.uuid = s.uuid " +
                "WHERE s.metric=? ORDER BY s.stat_value " + (descending ? "DESC" : "ASC") +
                ", LOWER(p.name) ASC, s.uuid ASC LIMIT ?";
        List<LeaderboardEntry> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, metric);
            ps.setInt(2, lim);
            try (ResultSet rs = ps.executeQuery()) {
                int rank = 1;
                while (rs.next()) {
                    out.add(new LeaderboardEntry(rank++, rs.getString(1), rs.getString(2), rs.getLong(3)));
                }
            }
        }
        return out;
    }

    /** Rang konsistent zur Bestenliste (Gleichstand: nach Name, dann UUID). rank=0/value=0 ohne Wert. */
    public RankResult rank(String metric, String playerUuid, boolean descending) throws SQLException {
        if (!isValidMetric(metric)) {
            throw new IllegalArgumentException("invalid metric (allowed: a-z 0-9 _, 1-32 chars)");
        }
        String uuid = normalizeUuid(playerUuid);
        try (Connection c = dataSource.getConnection()) {
            long value;
            String name;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT s.stat_value, p.name FROM lobby_stat s JOIN lobby_player p ON p.uuid = s.uuid WHERE s.uuid=? AND s.metric=?")) {
                ps.setString(1, uuid);
                ps.setString(2, metric);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new RankResult(0, 0);
                    }
                    value = rs.getLong(1);
                    name = rs.getString(2) == null ? "" : rs.getString(2);
                }
            }
            String cmp = descending ? ">" : "<";
            String sql = "SELECT COUNT(*) FROM lobby_stat s JOIN lobby_player p ON p.uuid = s.uuid WHERE s.metric=? AND (" +
                    "s.stat_value " + cmp + " ? OR (s.stat_value = ? AND (LOWER(p.name) < LOWER(?) OR (LOWER(p.name) = LOWER(?) AND s.uuid < ?))))";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, metric);
                ps.setLong(2, value);
                ps.setLong(3, value);
                ps.setString(4, name);
                ps.setString(5, name);
                ps.setString(6, uuid);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new RankResult(rs.getLong(1) + 1, value);
                }
            }
        }
    }

    // ------------------------------------------------------------------ Transaktions-Helfer

    @FunctionalInterface
    private interface TxWork<T> {
        T run(Connection c) throws SQLException;
    }

    private static final class PlayerRow {
        final String name;
        final List<String> owned;

        PlayerRow(String name, List<String> owned) {
            this.name = name;
            this.owned = owned;
        }
    }

    private <T> T inTransaction(String uuid, TxWork<T> work) throws SQLException {
        ReentrantLock lock = mysql ? locks[Math.floorMod(uuid.hashCode(), STRIPES)] : locks[0];
        lock.lock();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAuto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                maybeCleanup(c);
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException ignored) {
                    // Rollback-Fehler dem Original-Fehler unterordnen
                }
                throw e;
            } finally {
                try {
                    c.setAutoCommit(oldAuto);
                } catch (SQLException ignored) {
                    // Verbindung wird vom Pool zurueckgesetzt
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean requestSeen(Connection c, String requestId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM lobby_request WHERE request_id=?")) {
            ps.setString(1, requestId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void insertRequest(Connection c, String requestId, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lobby_request(request_id, created_at) VALUES (?,?)")) {
            ps.setString(1, requestId);
            ps.setLong(2, now);
            ps.executeUpdate();
        }
    }

    /** Legt die Spielerzeile bei Bedarf an und sperrt sie (MySQL: FOR UPDATE). */
    private PlayerRow lockPlayerRow(Connection c, String uuid, String name, long now) throws SQLException {
        String insert = (mysql ? "INSERT IGNORE" : "INSERT OR IGNORE")
                + " INTO lobby_player(uuid, name, updated_at, owned_json) VALUES (?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setString(1, uuid);
            ps.setString(2, name == null ? "" : name);
            ps.setLong(3, now);
            ps.setString(4, "[]");
            ps.executeUpdate();
        }
        String select = "SELECT name, owned_json FROM lobby_player WHERE uuid=?" + (mysql ? " FOR UPDATE" : "");
        try (PreparedStatement ps = c.prepareStatement(select)) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("lobby_player row missing after insert");
                }
                return new PlayerRow(rs.getString(1) == null ? "" : rs.getString(1), parseOwned(rs.getString(2)));
            }
        }
    }

    private boolean addOwned(List<String> owned, List<String> add) {
        boolean changed = false;
        Set<String> set = new LinkedHashSet<>(owned);
        for (String o : add) {
            if (set.add(o)) {
                owned.add(o);
                changed = true;
            }
        }
        if (owned.size() > MAX_OWNED) {
            throw new IllegalArgumentException("too many owned entries (max " + MAX_OWNED + ")");
        }
        return changed;
    }

    private void writePlayerRow(Connection c, String uuid, String name, long now, List<String> ownedOrNull) throws SQLException {
        if (ownedOrNull != null) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE lobby_player SET name=?, updated_at=?, owned_json=? WHERE uuid=?")) {
                ps.setString(1, name);
                ps.setLong(2, now);
                ps.setString(3, gson.toJson(ownedOrNull));
                ps.setString(4, uuid);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = c.prepareStatement("UPDATE lobby_player SET name=?, updated_at=? WHERE uuid=?")) {
                ps.setString(1, name);
                ps.setLong(2, now);
                ps.setString(3, uuid);
                ps.executeUpdate();
            }
        }
    }

    private Map<String, Long> loadDocVersions(Connection c, String uuid) throws SQLException {
        Map<String, Long> versions = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT doc_key, version FROM lobby_doc WHERE uuid=?")) {
            ps.setString(1, uuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    versions.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return versions;
    }

    private void upsertStat(Connection c, String uuid, String metric, long value) throws SQLException {
        String sql = mysql
                ? "INSERT INTO lobby_stat(uuid, metric, stat_value) VALUES (?,?,?) ON DUPLICATE KEY UPDATE stat_value=VALUES(stat_value)"
                : "INSERT INTO lobby_stat(uuid, metric, stat_value) VALUES (?,?,?) ON CONFLICT(uuid, metric) DO UPDATE SET stat_value=excluded.stat_value";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid);
            ps.setString(2, metric);
            ps.setLong(3, value);
            ps.executeUpdate();
        }
    }

    private void upsertDoc(Connection c, String uuid, String key, long version, String json) throws SQLException {
        String sql = mysql
                ? "INSERT INTO lobby_doc(uuid, doc_key, version, json) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE version=VALUES(version), json=VALUES(json)"
                : "INSERT INTO lobby_doc(uuid, doc_key, version, json) VALUES (?,?,?,?) ON CONFLICT(uuid, doc_key) DO UPDATE SET version=excluded.version, json=excluded.json";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid);
            ps.setString(2, key);
            ps.setLong(3, version);
            ps.setString(4, json);
            ps.executeUpdate();
        }
    }

    /** Raeumt Idempotenz-Eintraege aelter als 24h hoechstens alle 10 Minuten auf (best effort, nach dem Commit). */
    private void maybeCleanup(Connection c) {
        long now = System.currentTimeMillis();
        if (now - lastCleanupAt < CLEANUP_INTERVAL_MS) {
            return;
        }
        lastCleanupAt = now;
        cleanupRequests(c, now - REQUEST_TTL_MS);
    }

    /** Fuer Tests und Wartung: loescht Requests mit created_at < cutoff. */
    public int cleanupRequestsOlderThan(long cutoffMs) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM lobby_request WHERE created_at < ?")) {
            ps.setLong(1, cutoffMs);
            return ps.executeUpdate();
        }
    }

    private void cleanupRequests(Connection c, long cutoff) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM lobby_request WHERE created_at < ?")) {
            ps.setLong(1, cutoff);
            ps.executeUpdate();
            if (!c.getAutoCommit()) {
                c.commit();
            }
        } catch (SQLException ignored) {
            // Aufraeumen ist best effort
        }
    }

    static long clampAdd(long current, long delta) {
        long sum;
        try {
            sum = Math.addExact(current, delta);
        } catch (ArithmeticException overflow) {
            return delta > 0 ? Long.MAX_VALUE : 0L;
        }
        return Math.max(0L, sum);
    }
}

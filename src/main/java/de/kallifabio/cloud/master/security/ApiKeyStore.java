package de.kallifabio.cloud.master.security;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import de.kallifabio.cloud.libs.logging.CentralLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Persistente, benannte API-Keys und eigene Rollen.
 *
 * Es wird nie der Klartext-Key gespeichert, nur der SHA-256-Hash. Der Klartext wird genau einmal beim
 * Erstellen zurueckgegeben. Die in der Config hinterlegten Keys (Admin/Dashboard/Owner/Operator) bleiben
 * unveraendert gueltig und laufen weiterhin ueber die bisherigen Maps im {@code CloudHttpServer}.
 */
public final class ApiKeyStore {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long TOUCH_PERSIST_INTERVAL_MS = 60_000L;

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Map<String, StoredKey> byHash = new HashMap<>();
    private final Map<String, StoredKey> byId = new LinkedHashMap<>();
    private final Map<String, Set<String>> roles = new LinkedHashMap<>();
    private long lastPersistAt = 0L;
    private boolean dirty = false;

    public ApiKeyStore(Path file) {
        this.file = file;
        load();
    }

    /** Liest die Datei neu (nach dem Abgleich mit einem anderen Master). */
    public synchronized void reload() {
        byHash.clear();
        byId.clear();
        roles.clear();
        load();
    }

    public synchronized CreatedKey create(String name, String role, long expiresAt, String createdBy) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name required");
        }
        String normalizedRole = normalizeRole(role);
        if (!ApiPermissions.isBuiltInRole(normalizedRole) && !roles.containsKey(normalizedRole.toLowerCase(Locale.ROOT))
                && !ApiPermissions.PLUGIN_ROLES.containsKey(normalizedRole.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unknown role: " + role);
        }
        if ("OWNER".equals(normalizedRole)) {
            throw new IllegalArgumentException("OWNER keys can only be set in the config");
        }
        for (StoredKey existing : byId.values()) {
            if (!existing.revoked && existing.name.equalsIgnoreCase(name.trim())) {
                throw new IllegalArgumentException("A key with this name already exists");
            }
        }
        byte[] random = new byte[24];
        RANDOM.nextBytes(random);
        StringBuilder plain = new StringBuilder("kc_");
        for (byte b : random) {
            plain.append(String.format("%02x", b));
        }
        StoredKey key = new StoredKey();
        key.id = UUID.randomUUID().toString().substring(0, 8);
        key.name = name.trim();
        key.role = normalizedRole;
        key.hash = sha256(plain.toString());
        key.prefix = plain.substring(0, 9);
        key.createdAt = System.currentTimeMillis();
        key.createdBy = createdBy == null ? "unknown" : createdBy;
        key.expiresAt = expiresAt;
        byHash.put(key.hash, key);
        byId.put(key.id, key);
        persist();
        return new CreatedKey(plain.toString(), key.copy());
    }

    /** Liefert den gueltigen Key (nicht widerrufen, nicht abgelaufen) oder null. */
    public synchronized StoredKey find(String plainKey) {
        if (plainKey == null || plainKey.isBlank()) {
            return null;
        }
        StoredKey key = byHash.get(sha256(plainKey));
        if (key == null || key.revoked) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (key.expiresAt > 0 && key.expiresAt < now) {
            return null;
        }
        key.lastUsedAt = now;
        dirty = true;
        if (now - lastPersistAt > TOUCH_PERSIST_INTERVAL_MS) {
            persist();
        }
        return key;
    }

    public synchronized boolean revoke(String idOrName) {
        for (StoredKey key : byId.values()) {
            if (!key.revoked && (key.id.equalsIgnoreCase(idOrName) || key.name.equalsIgnoreCase(idOrName))) {
                key.revoked = true;
                key.revokedAt = System.currentTimeMillis();
                persist();
                return true;
            }
        }
        return false;
    }

    /** Ersetzt den Key unter gleicher ID/Name/Rolle. Der alte Key ist sofort ungueltig. Gibt den neuen Klartext zurueck. */
    public synchronized CreatedKey rotate(String idOrName, String rotatedBy) {
        for (StoredKey key : byId.values()) {
            if (!key.revoked && (key.id.equalsIgnoreCase(idOrName) || key.name.equalsIgnoreCase(idOrName))) {
                byte[] random = new byte[24];
                RANDOM.nextBytes(random);
                StringBuilder plain = new StringBuilder("kc_");
                for (byte b : random) {
                    plain.append(String.format("%02x", b));
                }
                byHash.remove(key.hash);
                key.hash = sha256(plain.toString());
                key.prefix = plain.substring(0, 9);
                key.rotatedAt = System.currentTimeMillis();
                key.rotatedBy = rotatedBy == null ? "unknown" : rotatedBy;
                byHash.put(key.hash, key);
                persist();
                return new CreatedKey(plain.toString(), key.copy());
            }
        }
        throw new IllegalArgumentException("Key not found: " + idOrName);
    }

    /** Aktive Keys, die innerhalb von {@code withinMs} ablaufen (oder schon abgelaufen, aber nicht widerrufen sind). */
    public synchronized List<StoredKey> expiringWithin(long withinMs) {
        long now = System.currentTimeMillis();
        List<StoredKey> result = new ArrayList<>();
        for (StoredKey key : byId.values()) {
            if (!key.revoked && key.expiresAt > 0 && key.expiresAt - now <= withinMs) {
                result.add(key.copy());
            }
        }
        return result;
    }

    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (StoredKey key : byId.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", key.id);
            item.put("name", key.name);
            item.put("role", key.role);
            item.put("prefix", key.prefix);
            item.put("createdAt", key.createdAt);
            item.put("createdBy", key.createdBy);
            item.put("expiresAt", key.expiresAt);
            item.put("lastUsedAt", key.lastUsedAt);
            item.put("rotatedAt", key.rotatedAt);
            item.put("expiresInDays", key.expiresAt > 0 ? (key.expiresAt - System.currentTimeMillis()) / 86_400_000L : null);
            item.put("revoked", key.revoked);
            item.put("expired", key.expiresAt > 0 && key.expiresAt < System.currentTimeMillis());
            result.add(item);
        }
        return result;
    }

    public synchronized void defineRole(String name, Set<String> permissions) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9_-]{2,32}")) {
            throw new IllegalArgumentException("Role name must match [a-z0-9_-]{2,32}");
        }
        if (ApiPermissions.isBuiltInRole(normalized) || ApiPermissions.PLUGIN_ROLES.containsKey(normalized)) {
            throw new IllegalArgumentException("Built-in roles cannot be redefined");
        }
        Set<String> cleaned = new TreeSet<>();
        for (String permission : permissions) {
            String p = permission == null ? "" : permission.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) {
                continue;
            }
            boolean wildcard = p.equals("*") || (p.endsWith(".*") && p.length() > 2);
            if (!wildcard && !ApiPermissions.knownPermissions().contains(p)) {
                throw new IllegalArgumentException("Unknown permission: " + p);
            }
            cleaned.add(p);
        }
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("At least one permission required");
        }
        roles.put(normalized, cleaned);
        persist();
    }

    public synchronized boolean deleteRole(String name) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        for (StoredKey key : byId.values()) {
            if (!key.revoked && key.role.equalsIgnoreCase(normalized)) {
                throw new IllegalArgumentException("Role is still used by key " + key.name);
            }
        }
        boolean removed = roles.remove(normalized) != null;
        if (removed) {
            persist();
        }
        return removed;
    }

    public synchronized Map<String, Set<String>> roles() {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        roles.forEach((k, v) -> copy.put(k, new TreeSet<>(v)));
        return copy;
    }

    public synchronized Set<String> permissionsOf(String role) {
        Set<String> pluginRole = ApiPermissions.PLUGIN_ROLES.get(role == null ? "" : role.toLowerCase(Locale.ROOT));
        if (pluginRole != null) {
            return new TreeSet<>(pluginRole);
        }
        Set<String> perms = roles.get(role == null ? "" : role.toLowerCase(Locale.ROOT));
        return perms == null ? Set.of() : new TreeSet<>(perms);
    }

    public synchronized void flush() {
        if (dirty) {
            persist();
        }
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return "VIEWER";
        }
        String trimmed = role.trim();
        return ApiPermissions.isBuiltInRole(trimmed) ? trimmed.toUpperCase(Locale.ROOT) : trimmed.toLowerCase(Locale.ROOT);
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            State state = gson.fromJson(Files.readString(file, StandardCharsets.UTF_8), State.class);
            if (state == null) {
                return;
            }
            if (state.keys != null) {
                for (StoredKey key : state.keys) {
                    if (key == null || key.hash == null || key.id == null) {
                        continue;
                    }
                    byHash.put(key.hash, key);
                    byId.put(key.id, key);
                }
            }
            if (state.roles != null) {
                state.roles.forEach((name, perms) -> roles.put(name.toLowerCase(Locale.ROOT), new TreeSet<>(perms)));
            }
        } catch (Exception e) {
            CentralLogger.error("ApiKeyStore", "Konnte " + file + " nicht lesen: " + e.getMessage(), e);
        }
    }

    private void persist() {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            State state = new State();
            state.keys = new ArrayList<>(byId.values());
            state.roles = new LinkedHashMap<>();
            roles.forEach((k, v) -> state.roles.put(k, new ArrayList<>(v)));
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, gson.toJson(state), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            lastPersistAt = System.currentTimeMillis();
            dirty = false;
        } catch (IOException e) {
            CentralLogger.error("ApiKeyStore", "Konnte " + file + " nicht schreiben: " + e.getMessage(), e);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static final class StoredKey {
        public String id;
        public String name;
        public String role;
        public String hash;
        public String prefix;
        public String createdBy;
        public long createdAt;
        public long expiresAt;
        public long lastUsedAt;
        public long revokedAt;
        public long rotatedAt;
        public String rotatedBy;
        public boolean revoked;

        StoredKey copy() {
            StoredKey c = new StoredKey();
            c.id = id;
            c.name = name;
            c.role = role;
            c.prefix = prefix;
            c.createdBy = createdBy;
            c.createdAt = createdAt;
            c.expiresAt = expiresAt;
            c.lastUsedAt = lastUsedAt;
            return c;
        }
    }

    public record CreatedKey(String plainKey, StoredKey key) {
    }

    private static final class State {
        List<StoredKey> keys;
        Map<String, List<String>> roles;
    }
}

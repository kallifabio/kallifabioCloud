package de.kallifabio.cloud.master.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ApiSecurityTest {

    @TempDir
    Path dir;

    @Test
    void builtInRolesKeepTheirOldReach() {
        assertTrue(ApiPermissions.builtInAllows("VIEWER", ApiPermissions.required("/api/v1/servers", false)));
        assertFalse(ApiPermissions.builtInAllows("VIEWER", ApiPermissions.required("/api/v1/servers/start", true)));
        assertTrue(ApiPermissions.builtInAllows("OPERATOR", ApiPermissions.required("/api/v1/servers/start", true)));
        assertFalse(ApiPermissions.builtInAllows("OPERATOR", ApiPermissions.required("/api/v1/groups/create", true)));
        assertTrue(ApiPermissions.builtInAllows("ADMIN", ApiPermissions.required("/api/v1/groups/create", true)));
        // Key-/Rollenverwaltung nur fuer OWNER, auch lesend
        assertFalse(ApiPermissions.builtInAllows("ADMIN", ApiPermissions.required("/api/v1/auth/keys", false)));
        assertTrue(ApiPermissions.builtInAllows("OWNER", ApiPermissions.required("/api/v1/auth/keys", false)));
    }

    @Test
    void customRoleOnlyGetsWhatItWasGranted() {
        Set<String> lobbyPlugin = Set.of("read", "players.write", "selectors.*");

        assertTrue(ApiPermissions.customAllows(lobbyPlugin, ApiPermissions.required("/api/v1/servers", false)));
        assertTrue(ApiPermissions.customAllows(lobbyPlugin, ApiPermissions.required("/api/v1/players/save", true)));
        assertTrue(ApiPermissions.customAllows(lobbyPlugin, ApiPermissions.required("/api/v1/selectors/upsert", true)));
        assertFalse(ApiPermissions.customAllows(lobbyPlugin, ApiPermissions.required("/api/v1/servers/stop", true)));
        assertFalse(ApiPermissions.customAllows(lobbyPlugin, ApiPermissions.required("/api/v1/backups/restore", true)));
        assertTrue(ApiPermissions.customAllows(Set.of("*"), "keys.manage"));
    }

    @Test
    void keysAreStoredHashedAndSurviveRestart() throws Exception {
        Path file = dir.resolve("keys.json");
        ApiKeyStore store = new ApiKeyStore(file);
        store.defineRole("lobby-plugin", Set.of("read", "players.write"));
        ApiKeyStore.CreatedKey created = store.create("lobby-1", "lobby-plugin", 0L, "test");

        assertTrue(created.plainKey().startsWith("kc_"));
        assertFalse(Files.readString(file).contains(created.plainKey()), "plaintext key must never be persisted");

        ApiKeyStore reloaded = new ApiKeyStore(file);
        assertEquals("lobby-plugin", reloaded.find(created.plainKey()).role);
        assertNull(reloaded.find(created.plainKey() + "x"));
        assertEquals(Set.of("players.write", "read"), reloaded.permissionsOf("lobby-plugin"));
    }

    @Test
    void revokedAndExpiredKeysAreRejected() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        ApiKeyStore.CreatedKey revoked = store.create("a", "VIEWER", 0L, "test");
        ApiKeyStore.CreatedKey expired = store.create("b", "VIEWER", System.currentTimeMillis() - 1000, "test");

        assertNotNull(store.find(revoked.plainKey()));
        assertTrue(store.revoke("a"));
        assertNull(store.find(revoked.plainKey()));
        assertNull(store.find(expired.plainKey()));
    }

    @Test
    void ownerKeysAndUnknownRolesCannotBeCreatedViaStore() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        assertThrows(IllegalArgumentException.class, () -> store.create("x", "OWNER", 0L, "t"));
        assertThrows(IllegalArgumentException.class, () -> store.create("y", "no-such-role", 0L, "t"));
        assertThrows(IllegalArgumentException.class, () -> store.defineRole("admin", Set.of("read")));
        assertThrows(IllegalArgumentException.class, () -> store.defineRole("bad", Set.of("not.a.permission")));
    }

    @Test
    void rotationInvalidatesOldKeyAndKeepsIdentity() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        ApiKeyStore.CreatedKey first = store.create("lobby-1", "VIEWER", 0L, "t");

        ApiKeyStore.CreatedKey second = store.rotate("lobby-1", "tester");

        assertNotEquals(first.plainKey(), second.plainKey());
        assertNull(store.find(first.plainKey()), "old key must stop working immediately");
        assertEquals(first.key().id, store.find(second.plainKey()).id);
        assertEquals("VIEWER", store.find(second.plainKey()).role);
        assertThrows(IllegalArgumentException.class, () -> store.rotate("nope", "t"));
    }

    @Test
    void expiringKeysAreReported() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        store.create("soon", "VIEWER", System.currentTimeMillis() + 2 * 86_400_000L, "t");
        store.create("later", "VIEWER", System.currentTimeMillis() + 60 * 86_400_000L, "t");
        store.create("never", "VIEWER", 0L, "t");

        var expiring = store.expiringWithin(7L * 86_400_000L);

        assertEquals(1, expiring.size());
        assertEquals("soon", expiring.get(0).name);
    }

    @Test
    void roleInUseCannotBeDeleted() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        store.defineRole("temp", Set.of("read"));
        store.create("k", "temp", 0L, "t");
        assertThrows(IllegalArgumentException.class, () -> store.deleteRole("temp"));
        store.revoke("k");
        assertTrue(store.deleteRole("temp"));
    }

    @Test
    void auditRetentionDeletesOnlyOldAuditFiles() throws Exception {
        Path audit = dir.resolve("audit-retention");
        Files.createDirectories(audit);
        Files.writeString(audit.resolve("audit-2000-01-01.jsonl"), "x");
        Files.writeString(audit.resolve("audit-" + java.time.LocalDate.now() + ".jsonl"), "x");
        Files.writeString(audit.resolve("notes.txt"), "keep me");
        Files.writeString(audit.resolve("audit-notadate.jsonl"), "keep me too");

        assertEquals(1, new AuditLog(audit, () -> 30).purgeExpired());

        assertFalse(Files.exists(audit.resolve("audit-2000-01-01.jsonl")));
        assertTrue(Files.exists(audit.resolve("notes.txt")));
        assertTrue(Files.exists(audit.resolve("audit-notadate.jsonl")));
        assertEquals(0, new AuditLog(audit, () -> 0).purgeExpired(), "0 = keep forever");
    }

    @Test
    void auditLogKeepsRecordsAndFiltersByActor() {
        AuditLog log = new AuditLog(dir.resolve("audit"));
        log.record("r1", "key:a", "ADMIN", "1.2.3.4", "POST", "/api/v1/servers/start", 200, 5, null);
        log.record("r2", "key:b", "VIEWER", "1.2.3.5", "POST", "/api/v1/servers/stop", 403, 1, "FORBIDDEN");

        assertEquals(2, log.query(10, null, null, 0, null).size());
        assertEquals(1, log.query(10, "key:b", null, 0, null).size());
        assertEquals(1, log.query(10, null, null, 400, null).size());
        assertEquals("r2", log.query(10, null, null, 0, null).get(0).get("requestId"));
    }
}

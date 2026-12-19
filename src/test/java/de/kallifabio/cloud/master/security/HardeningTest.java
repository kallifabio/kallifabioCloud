package de.kallifabio.cloud.master.security;

import de.kallifabio.cloud.libs.SafeNames;
import de.kallifabio.cloud.master.template.TemplateManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class HardeningTest {

    @TempDir
    Path dir;

    @Test
    void secretsAreRecognised() {
        for (String key : new String[]{"CloudMaster.API.AdminKey", "CloudMaster.API.OwnerKey", "CloudMaster.API.ProxyPluginKey",
                "CloudMaster.Network.WrapperToken", "CloudMaster.Network.ForwardingSecret", "CloudMaster.Database.MySQL.Password",
                "CloudMaster.Database.Mongo.Uri", "CloudMaster.Alerts.WebhookUrl", "CloudMaster.Cloudflare.ApiToken",
                "CloudMaster.API.TLS.KeystorePassword"}) {
            assertTrue(ConfigAccessPolicy.isSecret(key), key);
        }
        for (String key : new String[]{"CloudMaster.MOTD.Line1", "CloudMaster.Overload.MaxCpuPercent", "CloudMaster.API.Port"}) {
            assertFalse(ConfigAccessPolicy.isSecret(key), key);
        }
    }

    @Test
    void securitySettingsNeedTheOwner() {
        for (String key : new String[]{"CloudMaster.API.OwnerKey", "cloudmaster.api.adminkey", "CloudMaster.Network.RequireWrapperToken",
                "CloudMaster.Modules.RequireTrust", "CloudMaster.Database.Type", "CloudMaster.API", "CloudMaster", "CloudMaster.Network"}) {
            assertTrue(ConfigAccessPolicy.requiresOwnerToChange(key), key);
        }
        assertFalse(ConfigAccessPolicy.requiresOwnerToChange("CloudMaster.MOTD.Line1"));
        assertFalse(ConfigAccessPolicy.requiresOwnerToChange("CloudMaster.Alerts.WebhookUrl"));
    }

    @Test
    void namesCannotEscapeADirectory() {
        for (String bad : new String[]{"..", ".", "../x", "a/b", "a\\b", "C:", "x..y", "", null}) {
            assertFalse(SafeNames.isSafe(bad), String.valueOf(bad));
        }
        assertTrue(SafeNames.isSafe("Lobby-replacement-1795866642562"));
        assertThrows(IllegalArgumentException.class, () -> new TemplateManager().rollback("..", "v1"));
        assertThrows(IllegalArgumentException.class, () -> new TemplateManager().rollback("Lobby", "../../x"));
        assertThrows(IllegalArgumentException.class, () -> new TemplateManager().createSnapshot(".."));
    }

    @Test
    void readingFilesNeedsAdmin() {
        String permission = ApiPermissions.required("/api/v1/files/read", false);
        assertEquals(ApiPermissions.FILES_READ, permission);
        assertFalse(ApiPermissions.builtInAllows("VIEWER", permission));
        assertFalse(ApiPermissions.builtInAllows("OPERATOR", permission));
        assertTrue(ApiPermissions.builtInAllows("ADMIN", permission));
    }

    @Test
    void pluginRolesGetExactlyWhatThePluginsCall() {
        ApiKeyStore store = new ApiKeyStore(dir.resolve("keys.json"));
        var lobby = store.permissionsOf("plugin-lobby");
        var proxy = store.permissionsOf("plugin-proxy");

        // Schreibpfade, die die beiden Plugins wirklich aufrufen
        for (String path : new String[]{"/api/v1/lobby/profile/update", "/api/v1/lobby/profile/spend", "/api/v1/party/create",
                "/api/v1/queue/join", "/api/v1/player/settings", "/api/v1/events/lobby"}) {
            assertTrue(ApiPermissions.customAllows(lobby, ApiPermissions.required(path, true)), "lobby " + path);
        }
        for (String path : new String[]{"/api/v1/selectors/upsert", "/api/v1/selectors/delete", "/api/v1/selectors/heartbeat",
                "/api/v1/selectors/preview"}) {
            assertTrue(ApiPermissions.customAllows(lobby, ApiPermissions.required(path, true)), "lobby " + path);
        }
        for (String path : new String[]{"/api/v1/punishments/upsert", "/api/v1/punishments/pardon", "/api/v1/clans/upsert",
                "/api/v1/clans/delete", "/api/v1/player/friends", "/api/v1/party/switch", "/api/v1/queue/join", "/api/v1/events/lobby"}) {
            assertTrue(ApiPermissions.customAllows(proxy, ApiPermissions.required(path, true)), "proxy " + path);
        }
        // und nichts Administratives
        for (String path : new String[]{"/api/v1/servers/stop", "/api/v1/config/set", "/api/v1/groups/create",
                "/api/v1/files/write", "/api/v1/auth/keys", "/api/v1/backups/restore", "/api/v1/console/send"}) {
            assertFalse(ApiPermissions.customAllows(lobby, ApiPermissions.required(path, true)), "lobby " + path);
            assertFalse(ApiPermissions.customAllows(proxy, ApiPermissions.required(path, true)), "proxy " + path);
        }
        assertFalse(ApiPermissions.customAllows(lobby, ApiPermissions.required("/api/v1/files/read", false)));
        assertThrows(IllegalArgumentException.class, () -> store.defineRole("plugin-lobby", java.util.Set.of("*")));
    }
}

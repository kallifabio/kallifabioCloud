package de.kallifabio.cloud.module;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ModuleTrustTest {

    @TempDir
    Path dir;

    public static class RouteModule extends CloudModule {
        @Override
        public void onEnable() {
            context().registerRoute("ping", request -> Map.of("pong", true));
        }
    }

    private void jar(String name, String capabilities) throws IOException {
        String descriptor = "{\"name\":\"" + name + "\",\"main\":\"" + RouteModule.class.getName() + "\""
                + (capabilities == null ? "" : ",\"capabilities\":" + capabilities) + "}";
        try (OutputStream os = Files.newOutputStream(dir.resolve(name + ".jar")); JarOutputStream out = new JarOutputStream(os)) {
            out.putNextEntry(new JarEntry("module.json"));
            out.write(descriptor.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    @Test
    void untrustedJarIsListedButNotLoaded() throws Exception {
        jar("Shady", "[\"routes\"]");
        ModuleManager manager = new ModuleManager(null, dir, true);

        manager.loadAll();

        Map<String, Object> entry = manager.list().get(0);
        assertEquals(Boolean.FALSE, entry.get("enabled"));
        assertEquals(Boolean.FALSE, entry.get("trusted"));
        assertNotNull(entry.get("sha256"));
        assertNull(manager.findRoute("Shady", "ping"));
        manager.unloadAll();
    }

    @Test
    void trustingEnablesTheModuleAndSurvivesRestart() throws Exception {
        jar("Shady", "[\"routes\"]");
        ModuleManager manager = new ModuleManager(null, dir, true);
        manager.loadAll();

        assertTrue(manager.trust("Shady"));
        assertNotNull(manager.findRoute("Shady", "ping"));
        manager.unloadAll();

        ModuleManager restarted = new ModuleManager(null, dir, true);
        restarted.loadAll();
        assertEquals(Boolean.TRUE, restarted.list().get(0).get("enabled"));
        restarted.unloadAll();
    }

    @Test
    void changedJarLosesItsTrust() throws Exception {
        jar("Shady", "[\"routes\"]");
        ModuleManager manager = new ModuleManager(null, dir, true);
        manager.loadAll();
        manager.trust("Shady");
        manager.unloadAll();

        jar("Shady", "[\"routes\",\"scheduler\"]"); // anderer Inhalt -> anderer Hash

        ModuleManager restarted = new ModuleManager(null, dir, true);
        restarted.loadAll();
        assertEquals(Boolean.FALSE, restarted.list().get(0).get("enabled"));
        restarted.unloadAll();
    }

    @Test
    void undeclaredCapabilityBlocksTheModule() throws Exception {
        jar("Sneaky", null); // registriert eine Route, hat aber keine Capability deklariert
        ModuleManager manager = new ModuleManager(null, dir, false);

        manager.loadAll();

        Map<String, Object> entry = manager.list().get(0);
        assertEquals(Boolean.FALSE, entry.get("enabled"));
        assertTrue(String.valueOf(entry.get("error")).contains("capability"));
        manager.unloadAll();
    }
}

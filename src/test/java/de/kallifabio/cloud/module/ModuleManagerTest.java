package de.kallifabio.cloud.module;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ModuleManagerTest {

    private static final Path JAR = Path.of("modules", "zz-test-module.jar");
    private ModuleManager manager;

    public static class TestModule extends CloudModule {
        static volatile boolean enabled;
        static volatile boolean disabled;

        @Override
        public void onEnable() {
            enabled = true;
            context().registerRoute("ping", request -> Map.of("pong", true));
        }

        @Override
        public void onDisable() {
            disabled = true;
        }
    }

    public static class BrokenModule extends CloudModule {
        @Override
        public void onEnable() {
            throw new IllegalStateException("boom");
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        TestModule.enabled = false;
        TestModule.disabled = false;
        Files.createDirectories(JAR.getParent());
        manager = new ModuleManager(null, Path.of("modules"), false);
    }

    @AfterEach
    void tearDown() throws IOException {
        manager.unloadAll();
        Files.deleteIfExists(JAR);
        Files.deleteIfExists(Path.of("modules", "ZzTestModule"));
        try {
            Files.deleteIfExists(Path.of("modules"));
        } catch (IOException ignored) {
        }
    }

    @Test
    void loadsJarModuleRegistersRouteAndCleansUpOnDisable() throws IOException {
        writeJar("{\"name\":\"ZzTestModule\",\"version\":\"1.2\",\"main\":\"" + TestModule.class.getName() + "\",\"capabilities\":[\"routes\"]}");

        manager.loadAll();

        assertTrue(TestModule.enabled);
        assertNotNull(manager.findRoute("ZzTestModule", "ping"));
        List<Map<String, Object>> list = manager.list();
        assertEquals(1, list.size());
        assertEquals(Boolean.TRUE, list.get(0).get("enabled"));
        assertEquals("1.2", list.get(0).get("version"));

        assertTrue(manager.disableModule("ZzTestModule"));
        assertTrue(TestModule.disabled);
        assertNull(manager.findRoute("ZzTestModule", "ping"));
    }

    @Test
    void failingModuleIsReportedAndDoesNotBreakOthers() throws IOException {
        writeJar("{\"name\":\"ZzTestModule\",\"main\":\"" + BrokenModule.class.getName() + "\"}");

        manager.loadAll();

        Map<String, Object> entry = manager.list().get(0);
        assertEquals(Boolean.FALSE, entry.get("enabled"));
        assertNotNull(entry.get("error"));
    }

    @Test
    void jarWithoutDescriptorIsIgnored() throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(JAR))) {
            out.putNextEntry(new JarEntry("readme.txt"));
            out.write("x".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        manager.loadAll();

        assertTrue(manager.list().isEmpty());
    }

    private void writeJar(String descriptor) throws IOException {
        try (OutputStream os = Files.newOutputStream(JAR); JarOutputStream out = new JarOutputStream(os)) {
            out.putNextEntry(new JarEntry("module.json"));
            out.write(descriptor.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }
}

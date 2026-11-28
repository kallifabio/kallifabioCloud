package de.kallifabio.cloud.master.backup;

import de.kallifabio.cloud.master.events.EventTimelineService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Arbeitet auf eindeutig benannten Verzeichnissen unterhalb von templates/ und servers/ und raeumt danach auf. */
class BackupManagerTest {

    private static final String GROUP = "ZzBackupTestGroup";
    private static final String SERVER = "ZzBackupTest-1";
    private final AtomicBoolean running = new AtomicBoolean(false);
    private BackupManager manager;
    private String createdBackup;

    @BeforeEach
    void setUp() throws IOException {
        manager = new BackupManager(new EventTimelineService(), name -> running.get() && SERVER.equals(name));
        Files.createDirectories(Path.of("templates", GROUP));
        Files.writeString(Path.of("templates", GROUP, "server.properties"), "motd=original");
        Path world = Path.of("servers", GROUP, SERVER, "world");
        Files.createDirectories(world);
        Files.writeString(world.resolve("level.dat"), "level-original");
        Files.writeString(world.resolve("session.lock"), "lock");
    }

    @AfterEach
    void tearDown() throws IOException {
        delete(Path.of("templates", GROUP));
        delete(Path.of("servers", GROUP));
        delete(Path.of("restore_staging"));
        delete(Path.of("restore_safety"));
        if (createdBackup != null) {
            Files.deleteIfExists(Path.of("backups", createdBackup));
        }
        for (String dir : new String[]{"backups", "servers", "templates"}) {
            try {
                Files.deleteIfExists(Path.of(dir)); // nur wenn leer
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    void templateBackupCanBeRestoredAndKeepsSafetyCopy() throws IOException {
        createdBackup = (String) manager.createBackup("templates", GROUP, null, "test", false).get("name");
        Files.writeString(Path.of("templates", GROUP, "server.properties"), "motd=broken");

        Map<String, Object> result = manager.restoreApply(createdBackup);

        assertEquals("motd=original", Files.readString(Path.of("templates", GROUP, "server.properties")));
        assertNotNull(result.get("safetyCopy"));
        assertTrue(Files.exists(Path.of(String.valueOf(result.get("safetyCopy")))));
    }

    @Test
    void worldBackupSkipsSessionLockAndRestoresWorld() throws IOException {
        createdBackup = (String) manager.createBackup("worlds", GROUP, SERVER, "test", false).get("name");
        Path level = Path.of("servers", GROUP, SERVER, "world", "level.dat");
        Files.writeString(level, "level-corrupt");

        manager.restoreApply(createdBackup);

        assertEquals("level-original", Files.readString(level));
        assertFalse(Files.exists(Path.of("restore_staging", createdBackup.replace(".zip", "-apply"),
                "worlds", GROUP, SERVER, "world", "session.lock")));
    }

    @Test
    void worldRestoreIsRefusedWhileServerRuns() {
        createdBackup = (String) manager.createBackup("worlds", GROUP, SERVER, "test", false).get("name");
        running.set(true);

        assertThrows(IllegalStateException.class, () -> manager.restoreApply(createdBackup));
    }

    @Test
    void rejectsPathTraversalInGroupName() {
        assertThrows(IllegalArgumentException.class, () -> manager.createBackup("templates", "..", null, "x", false));
        assertThrows(IllegalArgumentException.class, () -> manager.createBackup("worlds", GROUP, "../x", "x", false));
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(path)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}

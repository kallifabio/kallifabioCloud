package de.kallifabio.cloud.master.backup;

import de.kallifabio.cloud.master.events.EventTimelineService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class WorldArchiveTest {

    @TempDir
    Path tmp;

    private Path serverWithWorld(Path root, String group, String server, String content) throws IOException {
        Path world = root.resolve(group).resolve(server).resolve("world");
        Files.createDirectories(world.resolve("region"));
        Files.writeString(world.resolve("level.dat"), content);
        Files.writeString(world.resolve("region").resolve("r.0.0.mca"), "chunks-" + content);
        Files.writeString(world.resolve("session.lock"), "lock");
        Files.writeString(root.resolve(group).resolve(server).resolve("server.properties"), "not-a-world");
        return root.resolve(group).resolve(server);
    }

    @Test
    void backupContainsOnlyWorldsAndSkipsSessionLock() throws Exception {
        Path serverDir = serverWithWorld(tmp.resolve("servers"), "Lobby", "Lobby-1", "v1");
        Path zip = tmp.resolve("b.zip");
        try (OutputStream out = Files.newOutputStream(zip)) {
            WorldArchive.writeWorldsBackup(serverDir, "Lobby", "Lobby-1", out);
        }
        try (ZipFile file = new ZipFile(zip.toFile())) {
            assertNotNull(file.getEntry("manifest.json"));
            assertNotNull(file.getEntry("worlds/Lobby/Lobby-1/world/level.dat"));
            assertNotNull(file.getEntry("worlds/Lobby/Lobby-1/world/region/r.0.0.mca"));
            assertNull(file.getEntry("worlds/Lobby/Lobby-1/world/session.lock"));
            assertNull(file.getEntry("worlds/Lobby/Lobby-1/server.properties"));
        }
    }

    @Test
    void restoreReplacesWorldAndKeepsSafetyCopy() throws Exception {
        Path servers = tmp.resolve("servers");
        Path serverDir = serverWithWorld(servers, "Lobby", "Lobby-1", "v1");
        Path zip = tmp.resolve("b.zip");
        try (OutputStream out = Files.newOutputStream(zip)) {
            WorldArchive.writeWorldsBackup(serverDir, "Lobby", "Lobby-1", out);
        }
        Files.writeString(serverDir.resolve("world").resolve("level.dat"), "corrupt");

        List<String> restored = WorldArchive.restoreWorlds(zip, servers, tmp.resolve("safety"), tmp.resolve("staging"), name -> false);

        assertEquals(1, restored.size());
        assertEquals("v1", Files.readString(serverDir.resolve("world").resolve("level.dat")));
        try (Stream<Path> safety = Files.walk(tmp.resolve("safety"))) {
            assertTrue(safety.anyMatch(p -> p.getFileName().toString().equals("level.dat")
                    && readQuietly(p).equals("corrupt")), "the corrupt world must be kept as safety copy");
        }
        assertTrue(Files.notExists(tmp.resolve("staging")) || isEmpty(tmp.resolve("staging")), "staging is cleaned up");
    }

    @Test
    void restoreRefusesRunningServerAndTouchesNothing() throws Exception {
        Path servers = tmp.resolve("servers");
        Path serverDir = serverWithWorld(servers, "Lobby", "Lobby-1", "v1");
        Path zip = tmp.resolve("b.zip");
        try (OutputStream out = Files.newOutputStream(zip)) {
            WorldArchive.writeWorldsBackup(serverDir, "Lobby", "Lobby-1", out);
        }
        Files.writeString(serverDir.resolve("world").resolve("level.dat"), "live-data");

        assertThrows(IllegalStateException.class, () ->
                WorldArchive.restoreWorlds(zip, servers, tmp.resolve("safety"), tmp.resolve("staging"), name -> true));

        assertEquals("live-data", Files.readString(serverDir.resolve("world").resolve("level.dat")));
    }

    @Test
    void restoreRejectsNonWorldsArchivesAndZipSlip() throws Exception {
        Path zip = tmp.resolve("evil.zip");
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new java.util.zip.ZipEntry("../../evil.txt"));
            out.write("x".getBytes());
            out.closeEntry();
        }
        assertThrows(IOException.class, () ->
                WorldArchive.restoreWorlds(zip, tmp.resolve("servers"), tmp.resolve("safety"), tmp.resolve("staging"), n -> false));
        assertFalse(Files.exists(tmp.getParent().resolve("evil.txt")));
    }

    @Test
    void freshWorldWithoutLevelDatIsStillDetected() throws Exception {
        // So sieht eine neue Welt auf einem laufenden Paper-Server aus, bevor zum ersten Mal gespeichert wurde.
        Path server = Files.createDirectories(tmp.resolve("servers/Lobby/Lobby-2"));
        Files.createDirectories(server.resolve("world/region"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "chunks");
        Files.createDirectories(server.resolve("world_nether/DIM-1"));
        Files.createDirectories(server.resolve("plugins"));

        List<Path> worlds = WorldArchive.findWorlds(server);

        assertEquals(List.of("world", "world_nether"), worlds.stream().map(p -> p.getFileName().toString()).toList());
    }

    @Test
    void backupWithoutWorldFails() throws Exception {
        Path empty = Files.createDirectories(tmp.resolve("servers/Lobby/Lobby-9"));
        assertThrows(IOException.class, () -> WorldArchive.writeWorldsBackup(empty, "Lobby", "Lobby-9", OutputStream.nullOutputStream()));
    }

    /** Archive, die der Wrapper packt, muss der Master mit seinem normalen Restore lesen koennen. */
    @Test
    void archiveIsCompatibleWithMasterBackupManager() throws Exception {
        String group = "ZzWorldArchiveGroup";
        Path serverDir = serverWithWorld(Path.of("servers"), group, "Zz-1", "v1");
        Path backups = Path.of("backups");
        Files.createDirectories(backups);
        Path zip = backups.resolve("zz-compat-test.zip");
        try {
            try (OutputStream out = Files.newOutputStream(zip)) {
                WorldArchive.writeWorldsBackup(serverDir, group, "Zz-1", out);
            }
            BackupManager manager = new BackupManager(new EventTimelineService());
            assertArrayEquals(new String[]{group, "Zz-1"}, manager.worldTarget("zz-compat-test.zip").orElseThrow());
            Files.writeString(serverDir.resolve("world").resolve("level.dat"), "broken");

            manager.restoreApply("zz-compat-test.zip");

            assertEquals("v1", Files.readString(serverDir.resolve("world").resolve("level.dat")));
        } finally {
            Files.deleteIfExists(zip);
            delete(Path.of("servers", group));
            delete(Path.of("restore_staging"));
            delete(Path.of("restore_safety"));
            for (String dir : new String[]{"backups", "servers"}) {
                try {
                    Files.deleteIfExists(Path.of(dir));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String readQuietly(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            return "";
        }
    }

    private static boolean isEmpty(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.findAny().isEmpty();
        }
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> s = Files.walk(path)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}

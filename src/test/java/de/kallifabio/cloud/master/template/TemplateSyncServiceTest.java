package de.kallifabio.cloud.master.template;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class TemplateSyncServiceTest {

    private static final String GROUP = "ZzSyncTestGroup";
    private final TemplateSyncService service = new TemplateSyncService();

    @BeforeEach
    void setUp() throws IOException {
        Path dir = Path.of("templates", GROUP);
        Files.createDirectories(dir.resolve("plugins"));
        Files.writeString(dir.resolve("server.properties"), "motd=a");
        Files.writeString(dir.resolve("plugins").resolve("x.yml"), "k: v");
    }

    @AfterEach
    void tearDown() throws IOException {
        Path root = Path.of("templates");
        if (Files.exists(root)) {
            try (Stream<Path> walk = Files.walk(root.resolve(GROUP))) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (java.nio.file.NoSuchFileException ignored) {
            }
            try {
                Files.deleteIfExists(root);
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    void fingerprintChangesWhenAFileChanges() throws IOException {
        String before = service.fingerprint(GROUP, false).orElseThrow();
        service.invalidate(GROUP);
        Path file = Path.of("templates", GROUP, "server.properties");
        Files.writeString(file, "motd=changed-and-longer");
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000));

        assertNotEquals(before, service.fingerprint(GROUP, false).orElseThrow());
    }

    @Test
    void unknownTemplateHasNoFingerprint() throws IOException {
        assertTrue(service.fingerprint("ZzDoesNotExist", false).isEmpty());
    }

    @Test
    void archiveContainsAllFilesWithRelativePaths() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeArchive(GROUP, false, out);

        Set<String> names = new HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        assertTrue(names.contains("server.properties"));
        assertTrue(names.contains("plugins/x.yml"));
        assertTrue(names.stream().noneMatch(n -> n.startsWith("templates") || n.contains("..")));
    }

    @Test
    void rejectsUnsafeGroupNames() {
        for (String bad : new String[]{"..", ".", "../x", "a/b", "a\b", "", null, "x".repeat(65)}) {
            assertFalse(TemplateSyncService.isSafeGroupName(bad), String.valueOf(bad));
        }
        assertTrue(TemplateSyncService.isSafeGroupName("Lobby"));
        assertTrue(TemplateSyncService.isSafeGroupName("Bedwars-4x2_v1.2"));
    }
}

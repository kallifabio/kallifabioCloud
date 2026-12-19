package de.kallifabio.cloud.module.builtin.storage;

import de.kallifabio.cloud.module.builtin.storage.TemplateStorageSync.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Push/Pull zweier Cloud-Verzeichnisse ueber den S3-Ersatz. */
class TemplateStorageSyncTest {

    private static final String TARGET = "s3 test";

    @TempDir
    Path temp;

    private FakeS3 s3;
    private RemoteStore store;
    private Path first;
    private Path second;
    private TemplateStorageSync source;
    private TemplateStorageSync destination;

    @BeforeEach
    void start() throws IOException {
        s3 = new FakeS3();
        store = new S3Store(s3.settings(FakeS3.SECRET, "net work/templates"));
        first = temp.resolve("first");
        second = temp.resolve("second");
        source = new TemplateStorageSync(first);
        destination = new TemplateStorageSync(second);
    }

    @AfterEach
    void stop() {
        store.close();
        s3.close();
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static List<String> status(List<Result> results) {
        return results.stream().map(result -> result.template() + ":" + result.status()).toList();
    }

    private static List<Path> children(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(directory)) {
            return stream.toList();
        }
    }

    @Test
    void pushAndPullOnlyTransferChanges() throws IOException {
        write(first.resolve("templates/Lobby/server.properties"), "motd=one");
        write(first.resolve("templates/Lobby/plugins/a b$.jar"), "jar");
        Files.createDirectories(first.resolve("templates/Lobby/world"));
        write(first.resolve("templates/BedWars/x.yml"), "x");

        assertEquals(List.of("BedWars:pushed", "Lobby:pushed"), status(source.push(store, TARGET, "all")));
        assertEquals(List.of("BedWars:unchanged", "Lobby:unchanged"), status(source.push(store, TARGET, "all")));
        assertEquals(4, s3.objects.size()); // je ein Zip und ein Manifest
        assertTrue(s3.objects.containsKey("net work/templates/Lobby/manifest.json"));

        assertEquals(List.of("BedWars:pulled", "Lobby:pulled"), status(destination.pull(store, TARGET, "all")));
        assertEquals("motd=one", Files.readString(second.resolve("templates/Lobby/server.properties")));
        assertEquals("jar", Files.readString(second.resolve("templates/Lobby/plugins/a b$.jar")));
        assertTrue(Files.isDirectory(second.resolve("templates/Lobby/world")));
        assertFalse(Files.exists(second.resolve("templates_versions")));

        // Unveraenderter Speicher: lokale Aenderungen bleiben, nichts wird geladen.
        write(second.resolve("templates/Lobby/server.properties"), "motd=local");
        s3.requests.clear();
        assertEquals(List.of("Lobby:unchanged"), status(destination.pull(store, TARGET, "Lobby")));
        assertFalse(s3.requests.stream().anyMatch(request -> request.endsWith(".zip")));
        assertEquals("motd=local", Files.readString(second.resolve("templates/Lobby/server.properties")));

        write(first.resolve("templates/Lobby/server.properties"), "motd=two");
        Files.delete(first.resolve("templates/Lobby/plugins/a b$.jar"));
        assertEquals(List.of("Lobby:pushed"), status(source.push(store, TARGET, "Lobby")));
        assertEquals(4, s3.objects.size()); // das alte Zip ist weg

        assertEquals(List.of("Lobby:pulled"), status(destination.pull(store, TARGET, "Lobby")));
        assertEquals("motd=two", Files.readString(second.resolve("templates/Lobby/server.properties")));
        assertFalse(Files.exists(second.resolve("templates/Lobby/plugins/a b$.jar")));
        List<Path> versions = children(second.resolve("templates_versions/Lobby"));
        assertEquals(1, versions.size());
        assertEquals("motd=local", Files.readString(versions.get(0).resolve("server.properties")));
        assertEquals(List.of(), children(second.resolve("template_storage_tmp")));
    }

    @Test
    void identicalLocalContentIsNotReplaced() throws IOException {
        write(first.resolve("templates/Lobby/a.txt"), "a");
        write(second.resolve("templates/Lobby/a.txt"), "a");
        source.push(store, TARGET, "Lobby");
        assertEquals(List.of("Lobby:unchanged"), status(destination.pull(store, TARGET, "Lobby")));
        assertFalse(Files.exists(second.resolve("templates_versions")));
    }

    @Test
    void corruptArchiveLeavesTheTemplateAlone() throws IOException {
        write(first.resolve("templates/Lobby/a.txt"), "new");
        write(second.resolve("templates/Lobby/a.txt"), "old");
        source.push(store, TARGET, "Lobby");
        String zip = s3.objects.keySet().stream().filter(key -> key.endsWith(".zip")).findFirst().orElseThrow();
        byte[] data = s3.objects.get(zip).clone();
        data[data.length / 2] ^= 1;
        s3.objects.put(zip, data);

        Result result = destination.pull(store, TARGET, "Lobby").get(0);
        assertTrue(result.failed());
        assertTrue(result.message().contains("Checksum"), result.message());
        assertEquals("old", Files.readString(second.resolve("templates/Lobby/a.txt")));
        assertEquals(List.of(), children(second.resolve("template_storage_tmp")));
    }

    @Test
    void zipEntriesCannotLeaveTheTemplate() throws IOException {
        List<String> names = List.of("../evil.txt", "a/../../evil.txt", "/evil.txt", "C:/evil.txt", "a\\..\\evil.txt",
                "a/.. /evil.txt", "NUL", "a.txt:stream");
        for (String name : names) {
            Path zip = temp.resolve("bad.zip");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
                out.putNextEntry(new ZipEntry("ok.txt"));
                out.closeEntry();
                out.putNextEntry(new ZipEntry(name));
                out.write(1);
            }
            upload("Lobby", zip);
            Result result = destination.pull(store, TARGET, "Lobby").get(0);
            assertTrue(result.failed(), name);
            assertTrue(result.message().contains("Unsafe zip entry"), name + ": " + result.message());
            assertFalse(Files.exists(second.resolve("templates/Lobby")), name);
            try (Stream<Path> all = Files.walk(temp)) {
                assertFalse(all.anyMatch(path -> String.valueOf(path.getFileName()).equals("evil.txt")), name);
            }
        }
    }

    /** Legt ein Zip samt passendem Manifest in den Speicher, wie es ein fremder Schreiber koennte. */
    private void upload(String name, Path zip) throws IOException {
        String sha = TemplateArchive.sha256(zip);
        Path manifest = temp.resolve("manifest.json");
        Files.writeString(manifest, "{\"version\":1,\"template\":\"" + name + "\",\"sha256\":\"" + sha
                + "\",\"contentSha256\":\"" + sha + "\",\"size\":" + Files.size(zip) + "}", StandardCharsets.UTF_8);
        store.upload(name + "/" + sha + ".zip", zip);
        store.upload(name + "/manifest.json", manifest);
    }

    @Test
    void unsafeTemplateNamesAreRefused() throws IOException {
        for (String name : List.of("..", "../x", "a/b", "a\\b", "C:", "Lobby.", "")) {
            assertThrows(IllegalArgumentException.class, () -> destination.pull(store, TARGET, name), name);
            assertThrows(IllegalArgumentException.class, () -> source.push(store, TARGET, name), name);
        }
        // Namen aus dem Speicher werden genauso geprueft.
        s3.objects.put("net work/templates/../manifest.json", new byte[0]);
        s3.objects.put("net work/templates/a..b/manifest.json", new byte[0]);
        assertEquals(List.of(), destination.pull(store, TARGET, "all"));
    }

    @Test
    void oneBrokenTemplateDoesNotStopTheOthers() throws IOException {
        write(first.resolve("templates/Good/a.txt"), "a");
        source.push(store, TARGET, "Good");
        s3.objects.put("net work/templates/Bad/manifest.json", "{nonsense".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("Bad:error", "Good:pulled"), status(destination.pull(store, TARGET, "all")));
        // Ein Push repariert das kaputte Manifest.
        write(first.resolve("templates/Bad/a.txt"), "a");
        assertEquals(List.of("Bad:pushed"), status(source.push(store, TARGET, "Bad")));
    }

    @Test
    void listShowsBothSidesAndFollowsPagination() throws IOException {
        s3.pageSize = 1;
        write(first.resolve("templates/A/a.txt"), "a");
        write(first.resolve("templates/B/b.txt"), "b");
        source.push(store, TARGET, "all");
        write(second.resolve("templates/Local/c.txt"), "c");

        var list = destination.list(store, TARGET);
        assertEquals(List.of("A", "B", "Local"), list.stream().map(item -> item.get("template")).toList());
        assertEquals(Boolean.TRUE, list.get(0).get("remoteChanged"));
        assertEquals(Boolean.FALSE, list.get(2).get("remote"));
    }

    @Test
    void interruptedSwapIsRolledBack() throws IOException {
        write(second.resolve("templates_versions/Lobby/20260101-000000/a.txt"), "old");
        write(second.resolve("template_storage_tmp/Lobby.swap"), "20260101-000000");
        write(second.resolve("template_storage_tmp/Lobby-123/a.txt"), "half");
        destination.recover();
        assertEquals("old", Files.readString(second.resolve("templates/Lobby/a.txt")));
        assertEquals(List.of(), children(second.resolve("template_storage_tmp")));
    }

    @Test
    void wrongSecretIsReportedWithoutLeakingIt() throws IOException {
        try (RemoteStore wrong = new S3Store(s3.settings("wrong-secret-value", ""))) {
            IOException error = assertThrows(IOException.class, wrong::listTemplates);
            assertTrue(error.getMessage().contains("SignatureDoesNotMatch"), error.getMessage());
            assertFalse(error.getMessage().contains("wrong-secret-value"));
        }
    }

    @Test
    void emptyPrefixWorks() throws IOException {
        try (RemoteStore plain = new S3Store(s3.settings(FakeS3.SECRET, ""))) {
            write(first.resolve("templates/Lobby/a.txt"), "a");
            source.push(plain, TARGET, "Lobby");
            assertTrue(s3.objects.containsKey("Lobby/manifest.json"));
            assertEquals(List.of("Lobby"), plain.listTemplates());
        }
    }

    @Test
    void contentHashDependsOnContentNotOnTimestamps() throws IOException {
        Path directory = first.resolve("templates/Lobby");
        write(directory.resolve("a.txt"), "a");
        String written = TemplateArchive.write(directory, temp.resolve("a.zip"));
        Files.setLastModifiedTime(directory.resolve("a.txt"), FileTime.fromMillis(1000));
        assertEquals(written, TemplateArchive.contentHash(directory));
        write(directory.resolve("b.txt"), "");
        assertNotEquals(written, TemplateArchive.contentHash(directory));
    }
}

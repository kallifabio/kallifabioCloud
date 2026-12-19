package de.kallifabio.cloud.master.software;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SoftwareDownloaderTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private String base;
    private byte[] jar;
    private String sha;

    @BeforeEach
    void start() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.closeEntry();
        }
        jar = bytes.toByteArray();
        sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        route("/v3/projects/paper", "{\"versions\":{\"26.4\":[\"26.4\",\"26.4-rc-1\"],\"1.21\":[\"1.21.11\",\"1.21.10\",\"1.21\"]}}");
        route("/v3/projects/paper/versions/26.4", "{\"java\":{\"version\":{\"minimum\":25}}}");
        route("/v3/projects/paper/versions/1.21.11", "{\"version\":{\"java\":{\"version\":{\"minimum\":21}}}}");
        route("/v3/projects/paper/versions/1.21.10", "{\"java\":{\"version\":{\"minimum\":21}}}");
        route("/v3/projects/paper/versions/26.4/builds/latest", build(3, "ALPHA", sha));
        route("/v3/projects/paper/versions/1.21.11/builds/latest", build(133, "STABLE", sha));
        route("/v3/projects/paper/versions/1.21.10/builds/latest", build(100, "STABLE", "0".repeat(64)));
        server.createContext("/file.jar", exchange -> {
            exchange.sendResponseHeaders(200, jar.length);
            exchange.getResponseBody().write(jar);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String build(int id, String channel, String checksum) {
        return "{\"id\":" + id + ",\"channel\":\"" + channel + "\",\"downloads\":{\"server:default\":{\"url\":\"" + base
                + "/file.jar\",\"checksums\":{\"sha256\":\"" + checksum + "\"}}}}";
    }

    private void route(String path, String body) {
        server.createContext(path, exchange -> {
            boolean exact = exchange.getRequestURI().getPath().equals(path);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(exact ? 200 : 404, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private SoftwareDownloader downloader(int java) {
        return new SoftwareDownloader(java, Map.of("fill", base, "bungeecord", base));
    }

    @Test
    void latestMeansNewestStableVersionThatRunsOnThisJava() throws Exception {
        assertEquals("1.21.11", downloader(21).resolve("paper", "latest").version());
        assertEquals("1.21.11", downloader(25).resolve("paper", "latest").version(), "26.4 is only an alpha build");
        assertEquals("1.21.11", downloader(21).resolve("paper", "1.21").version());
        assertEquals("26.4", downloader(21).resolve("paper", "26.4").version(), "an exact version is always honoured");
        assertThrows(IOException.class, () -> downloader(17).resolve("paper", "latest"));
        assertThrows(IOException.class, () -> downloader(21).resolve("spigot", "latest"));
    }

    @Test
    void candidatesRespectPrefixesAndSkipPreReleases() {
        List<String> versions = List.of("3.6.0-SNAPSHOT", "3.5.1", "3.4.0", "4.0.0");
        assertEquals(List.of("3.5.1", "3.4.0"), SoftwareDownloader.candidates(versions, "3"));
        assertEquals(List.of("3.6.0-SNAPSHOT"), SoftwareDownloader.candidates(versions, "3.6.0-SNAPSHOT"));
    }

    @Test
    void wrongChecksumLeavesNoFile() throws Exception {
        SoftwareDownloader downloader = downloader(21);
        Path cache = tmp.resolve("cache");
        SoftwareDownloader.Artifact broken = downloader.resolve("paper", "1.21.10");
        assertThrows(IOException.class, () -> downloader.download(broken, cache));
        try (Stream<Path> files = Files.walk(cache)) {
            assertEquals(0, files.filter(Files::isRegularFile).count());
        }
        Path good = downloader.download(downloader.resolve("paper", "latest"), cache);
        assertArrayEquals(jar, Files.readAllBytes(good));
    }
}

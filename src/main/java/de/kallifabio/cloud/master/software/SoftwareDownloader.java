package de.kallifabio.cloud.master.software;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Laedt Server-Software von den offiziellen Quellen. {@code version} ist "latest", ein Praefix ("1.21", "3") oder
 * eine genaue Version; bei "latest"/Praefix zaehlt nur eine stabile Version, die mit dem vorhandenen Java laeuft.
 */
public final class SoftwareDownloader {

    public static final Set<String> SUPPORTED =
            Set.of("paper", "folia", "velocity", "waterfall", "purpur", "vanilla", "fabric", "bungeecord");

    private static final long MAX_BYTES = 400L * 1024 * 1024;
    private static final int MAX_VERSIONS_TO_TRY = 15;

    /** Fertig aufgeloest: was genau geladen wird. {@code checksum} ist null, wenn die Quelle keine liefert. */
    public record Artifact(String software, String version, String build, String url, String checksumAlgorithm, String checksum) {
    }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final int javaVersion;
    private final Map<String, String> bases;

    public SoftwareDownloader() {
        this(Runtime.version().feature(), Map.of(
                "fill", "https://fill.papermc.io",
                "purpur", "https://api.purpurmc.org",
                "mojang", "https://piston-meta.mojang.com",
                "fabric", "https://meta.fabricmc.net",
                "bungeecord", "https://ci.md-5.net"));
    }

    SoftwareDownloader(int javaVersion, Map<String, String> bases) {
        this.javaVersion = javaVersion;
        this.bases = bases;
    }

    public Artifact resolve(String software, String version) throws IOException, InterruptedException {
        String name = software == null ? "" : software.trim().toLowerCase(Locale.ROOT);
        String wanted = version == null || version.isBlank() ? "latest" : version.trim();
        return switch (name) {
            case "paper", "folia", "velocity", "waterfall" -> resolveFill(name, wanted);
            case "purpur" -> resolvePurpur(wanted);
            case "vanilla" -> resolveVanilla(wanted);
            case "fabric" -> resolveFabric(wanted);
            case "bungeecord" -> new Artifact(name, "latest", "lastSuccessfulBuild",
                    bases.get("bungeecord") + "/job/BungeeCord/lastSuccessfulBuild/artifact/bootstrap/target/BungeeCord.jar",
                    null, null);
            default -> throw new IOException("Keine Download-Quelle fuer '" + software + "' (moeglich: " + SUPPORTED + ")");
        };
    }

    /** Kandidaten in Suchreihenfolge (neueste zuerst). Eine genaue Version wird immer genommen. */
    /** Genaue Angabe nur, wenn es keine Unterversionen gibt: "1.21" meint die neueste 1.21.x, "1.21.4" genau diese. */
    static boolean isExact(List<String> versions, String wanted) {
        return versions.contains(wanted) && versions.stream().noneMatch(v -> v.startsWith(wanted + "."));
    }

    static List<String> candidates(List<String> newestFirst, String wanted) {
        if (isExact(newestFirst, wanted)) {
            return List.of(wanted);
        }
        List<String> result = new ArrayList<>();
        for (String version : newestFirst) {
            boolean stable = !version.contains("-");
            boolean matches = "latest".equalsIgnoreCase(wanted) || version.equals(wanted) || version.startsWith(wanted + ".");
            if (stable && matches) {
                result.add(version);
            }
        }
        return result;
    }

    private Artifact resolveFill(String project, String wanted) throws IOException, InterruptedException {
        String base = bases.get("fill") + "/v3/projects/" + project;
        List<String> versions = new ArrayList<>();
        for (Map.Entry<String, JsonElement> group : json(base).getAsJsonObject("versions").entrySet()) {
            group.getValue().getAsJsonArray().forEach(v -> versions.add(v.getAsString()));
        }
        boolean exact = isExact(versions, wanted);
        int tried = 0;
        for (String version : candidates(versions, wanted)) {
            if (++tried > MAX_VERSIONS_TO_TRY) {
                break;
            }
            JsonObject info = json(base + "/versions/" + version);
            if (!exact && requiredJava(info) > javaVersion) {
                continue;
            }
            JsonObject build = json(base + "/versions/" + version + "/builds/latest");
            if (!exact && !"STABLE".equalsIgnoreCase(text(build, "channel")) && !"RECOMMENDED".equalsIgnoreCase(text(build, "channel"))) {
                continue;
            }
            JsonObject download = build.getAsJsonObject("downloads").getAsJsonObject("server:default");
            return new Artifact(project, version, text(build, "id"), download.get("url").getAsString(),
                    "SHA-256", download.getAsJsonObject("checksums").get("sha256").getAsString());
        }
        throw new IOException("Keine passende Version von " + project + " fuer '" + wanted + "' und Java " + javaVersion);
    }

    private static int requiredJava(JsonObject versionInfo) {
        try {
            JsonObject version = versionInfo.has("version") ? versionInfo.getAsJsonObject("version") : versionInfo;
            return version.getAsJsonObject("java").getAsJsonObject("version").get("minimum").getAsInt();
        } catch (RuntimeException e) {
            return 0; // keine Angabe
        }
    }

    /** Vanilla-Manifest: liefert auch fuer Purpur und Fabric die noetige Java-Version einer Minecraft-Version. */
    private Map<String, String> releaseDescriptors() throws IOException, InterruptedException {
        Map<String, String> releases = new java.util.LinkedHashMap<>();
        for (JsonElement element : json(bases.get("mojang") + "/mc/game/version_manifest_v2.json").getAsJsonArray("versions")) {
            JsonObject version = element.getAsJsonObject();
            if ("release".equals(text(version, "type"))) {
                releases.put(version.get("id").getAsString(), version.get("url").getAsString());
            }
        }
        return releases;
    }

    private JsonObject newestRunnableRelease(List<String> versionsNewestFirst, Map<String, String> releases, String wanted)
            throws IOException, InterruptedException {
        boolean exact = isExact(versionsNewestFirst, wanted);
        int tried = 0;
        for (String version : candidates(versionsNewestFirst, wanted)) {
            String url = releases.get(version);
            if (url == null) {
                continue;
            }
            if (++tried > MAX_VERSIONS_TO_TRY) {
                break;
            }
            JsonObject descriptor = json(url);
            int required = descriptor.has("javaVersion") ? descriptor.getAsJsonObject("javaVersion").get("majorVersion").getAsInt() : 0;
            if (exact || required <= javaVersion) {
                descriptor.addProperty("id", version);
                return descriptor;
            }
        }
        throw new IOException("Keine passende Minecraft-Version fuer '" + wanted + "' und Java " + javaVersion);
    }

    private Artifact resolveVanilla(String wanted) throws IOException, InterruptedException {
        Map<String, String> releases = releaseDescriptors();
        JsonObject descriptor = newestRunnableRelease(new ArrayList<>(releases.keySet()), releases, wanted);
        JsonObject server = descriptor.getAsJsonObject("downloads").getAsJsonObject("server");
        return new Artifact("vanilla", descriptor.get("id").getAsString(), "release", server.get("url").getAsString(),
                "SHA-1", server.get("sha1").getAsString());
    }

    private Artifact resolvePurpur(String wanted) throws IOException, InterruptedException {
        List<String> versions = new ArrayList<>();
        json(bases.get("purpur") + "/v2/purpur").getAsJsonArray("versions").forEach(v -> versions.add(0, v.getAsString()));
        String version = newestRunnableRelease(versions, releaseDescriptors(), wanted).get("id").getAsString();
        JsonObject build = json(bases.get("purpur") + "/v2/purpur/" + version + "/latest");
        String number = build.get("build").getAsString();
        return new Artifact("purpur", version, number, bases.get("purpur") + "/v2/purpur/" + version + "/" + number + "/download",
                build.has("md5") ? "MD5" : null, build.has("md5") ? build.get("md5").getAsString() : null);
    }

    private Artifact resolveFabric(String wanted) throws IOException, InterruptedException {
        String base = bases.get("fabric") + "/v2/versions";
        List<String> games = new ArrayList<>();
        for (JsonElement element : jsonArray(base + "/game")) {
            if (element.getAsJsonObject().get("stable").getAsBoolean()) {
                games.add(element.getAsJsonObject().get("version").getAsString());
            }
        }
        String game = newestRunnableRelease(games, releaseDescriptors(), wanted).get("id").getAsString();
        String loader = firstStable(jsonArray(base + "/loader"));
        String installer = firstStable(jsonArray(base + "/installer"));
        return new Artifact("fabric", game, loader, base + "/loader/" + game + "/" + loader + "/" + installer + "/server/jar",
                null, null);
    }

    private static String firstStable(JsonArray versions) throws IOException {
        for (JsonElement element : versions) {
            if (element.getAsJsonObject().get("stable").getAsBoolean()) {
                return element.getAsJsonObject().get("version").getAsString();
            }
        }
        throw new IOException("Keine stabile Version gefunden");
    }

    /**
     * Laedt in {@code cache/<software>/<version>-<build>.jar}. Die Pruefsumme wird immer geprueft, wenn die Quelle
     * eine liefert; die Datei erscheint erst, wenn sie vollstaendig und korrekt ist.
     */
    public Path download(Artifact artifact, Path cache) throws IOException, InterruptedException {
        String safeVersion = (artifact.version() + "-" + artifact.build()).replaceAll("[^A-Za-z0-9_.-]", "_");
        Path target = cache.resolve(artifact.software()).resolve(safeVersion + ".jar");
        // Ohne Pruefsumme ist ein alter Stand nicht erkennbar (BungeeCord "lastSuccessfulBuild"): neu laden.
        if (Files.isRegularFile(target) && artifact.checksum() != null && artifact.checksum().equalsIgnoreCase(hash(target, artifact.checksumAlgorithm()))) {
            return target;
        }
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "download-", ".part");
        try {
            HttpResponse<InputStream> response = http.send(request(artifact.url(), Duration.ofMinutes(10)),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException("Download fehlgeschlagen: HTTP " + response.statusCode() + " " + artifact.url());
                }
                long total = 0;
                byte[] buffer = new byte[65536];
                try (var out = Files.newOutputStream(temp)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        total += read;
                        if (total > MAX_BYTES) {
                            throw new IOException("Download groesser als erlaubt: " + artifact.url());
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
            if (artifact.checksum() != null && !artifact.checksum().equalsIgnoreCase(hash(temp, artifact.checksumAlgorithm()))) {
                throw new IOException("Pruefsumme stimmt nicht: " + artifact.url());
            }
            byte[] magic = new byte[2];
            try (InputStream in = Files.newInputStream(temp)) {
                if (in.readNBytes(magic, 0, 2) != 2 || magic[0] != 'P' || magic[1] != 'K') {
                    throw new IOException("Antwort ist kein Jar: " + artifact.url());
                }
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String hash(Path file, String algorithm) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static HttpRequest request(String url, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .header("User-Agent", "KalliCloud-SoftwareDownload/1.0").GET().build();
    }

    private String body(String url) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(url, Duration.ofSeconds(30)),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " von " + url);
        }
        return response.body();
    }

    private JsonObject json(String url) throws IOException, InterruptedException {
        try {
            return JsonParser.parseString(body(url)).getAsJsonObject();
        } catch (IllegalStateException | com.google.gson.JsonSyntaxException e) {
            throw new IOException("Unerwartete Antwort von " + url);
        }
    }

    private JsonArray jsonArray(String url) throws IOException, InterruptedException {
        try {
            return JsonParser.parseString(body(url)).getAsJsonArray();
        } catch (IllegalStateException | com.google.gson.JsonSyntaxException e) {
            throw new IOException("Unerwartete Antwort von " + url);
        }
    }

    private static String text(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }
}

package de.kallifabio.cloud.wrapper;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.console.ConsoleColors;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.Master;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Holt Templates vom Master, wenn der Wrapper auf einem anderen Rechner laeuft. Im Combined-Modus (Master im
 * selben Prozess) entfaellt das, weil beide dasselbe Dateisystem nutzen. Authentifiziert wird mit dem
 * Wrapper-Token ({@code X-Wrapper-Token}), nicht mit einem API-Key.
 */
public final class TemplateSyncClient {

    private static final Path HASH_DIR = Path.of("data", "template-sync");

    private TemplateSyncClient() {
    }

    /**
     * @return true, wenn lokal ein (aktuelles) Template vorliegt oder nichts zu tun war
     */
    public static boolean syncIfRemote(ConfigManager cfg, String group, boolean testing) {
        if (Master.getInstance() != null || cfg == null || !cfg.isTemplateSyncEnabled()) {
            return true;
        }
        Path localDir = Path.of(testing ? "templates_test" : "templates", group);
        try {
            String base = baseUrl(cfg);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String query = "?group=" + URLEncoder.encode(group, StandardCharsets.UTF_8) + "&testing=" + testing;

            HttpResponse<String> manifest = http.send(request(cfg, base + "/api/v1/wrapper/templates/manifest" + query)
                    .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (manifest.statusCode() == 404) {
                log("Master hat kein Template fuer " + group + " - nutze lokale Kopie (falls vorhanden)");
                return Files.isDirectory(localDir);
            }
            if (manifest.statusCode() == 401 || manifest.statusCode() == 403) {
                throw new IOException("Master lehnt den Wrapper-Token ab (HTTP " + manifest.statusCode() + ")");
            }
            if (manifest.statusCode() / 100 != 2) {
                throw new IOException("Manifest-Abfrage fehlgeschlagen: HTTP " + manifest.statusCode());
            }
            JsonObject json = JsonParser.parseString(manifest.body()).getAsJsonObject();
            String remoteHash = json.get("hash").getAsString();
            Path hashFile = HASH_DIR.resolve((testing ? "t-" : "p-") + group + ".hash");
            if (Files.isDirectory(localDir) && Files.isRegularFile(hashFile) && remoteHash.equals(Files.readString(hashFile, StandardCharsets.UTF_8).trim())) {
                return true;
            }

            log("Lade Template " + group + " vom Master ...");
            Path zip = Files.createTempFile("template-" + group + "-", ".zip");
            try {
                HttpResponse<Path> archive = http.send(request(cfg, base + "/api/v1/wrapper/templates/archive" + query)
                        .GET().build(), HttpResponse.BodyHandlers.ofFile(zip));
                if (archive.statusCode() / 100 != 2) {
                    throw new IOException("Template-Download fehlgeschlagen: HTTP " + archive.statusCode());
                }
                replaceTemplate(zip, localDir);
                Files.createDirectories(HASH_DIR);
                Files.writeString(hashFile, remoteHash, StandardCharsets.UTF_8);
            } finally {
                Files.deleteIfExists(zip);
            }
            log("Template " + group + " synchronisiert");
            return true;
        } catch (Exception e) {
            boolean haveLocal = Files.isDirectory(localDir);
            CentralLogger.warn("TemplateSync", "Sync von " + group + " fehlgeschlagen: " + e.getMessage()
                    + (haveLocal ? " - nutze lokale Kopie" : ""));
            return haveLocal;
        }
    }

    static HttpRequest.Builder request(ConfigManager cfg, String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(10))
                .header("X-Wrapper-Token", cfg.getWrapperToken());
    }

    static String baseUrl(ConfigManager cfg) {
        MasterEndpoints.Endpoint active = MasterEndpoints.active();
        String scheme = cfg.isApiTlsEnabled() ? "https://" : "http://";
        boolean failedOver = active != null && !active.host().equals(cfg.getMasterConnectHost());
        String override = cfg.getTemplateSyncBaseUrl();
        if (!override.isEmpty() && !failedOver) {
            return override.replaceAll("/+$", "");
        }
        return active != null ? scheme + active.host() + ":" + active.apiPort()
                : scheme + cfg.getMasterConnectHost() + ":" + cfg.getApiPort();
    }

    /** Entpackt in ein Nachbarverzeichnis und tauscht dann aus, damit ein Abbruch das alte Template nicht zerstoert. */
    private static void replaceTemplate(Path zip, Path target) throws IOException {
        Path staging = target.resolveSibling(target.getFileName() + ".sync-new");
        deleteRecursive(staging);
        Files.createDirectories(staging);
        Path normalized = staging.toAbsolutePath().normalize();
        try (InputStream raw = Files.newInputStream(zip); ZipInputStream in = new ZipInputStream(raw)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                Path resolved = normalized.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(normalized)) {
                    throw new IOException("Unsicherer ZIP-Eintrag: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Files.createDirectories(resolved.getParent());
                    Files.copy(in, resolved, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        Path old = target.resolveSibling(target.getFileName() + ".sync-old");
        deleteRecursive(old);
        if (Files.exists(target)) {
            Files.move(target, old);
        }
        try {
            Files.move(staging, target);
        } catch (IOException e) {
            if (Files.exists(old)) {
                Files.move(old, target);
            }
            throw e;
        }
        deleteRecursive(old);
    }

    private static void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void log(String message) {
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() + " [TemplateSync] " + message);
    }
}

package de.kallifabio.cloud.master.software;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.SafeNames;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.software.ServerSoftware;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Legt die Server-Software in die Templates: automatisch, wenn eine Gruppe {@code Version} gesetzt hat und ihr
 * Template noch kein Jar enthaelt, oder per Befehl. Vorhandene Jars werden nie ohne ausdrueckliches Update ersetzt.
 */
public final class SoftwareManager {

    private static final long RETRY_AFTER_FAILURE_MS = 5 * 60_000L;

    private final ConfigManager config;
    private final SoftwareDownloader downloader;
    private final Path root;
    private final Map<String, CompletableFuture<String>> running = new ConcurrentHashMap<>();
    private final Map<String, Long> failedAt = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "software-download");
        t.setDaemon(true);
        return t;
    });

    public SoftwareManager(ConfigManager config, SoftwareDownloader downloader, Path root) {
        this.config = config;
        this.downloader = downloader;
        this.root = root;
    }

    private Path templateDir(String group) {
        return root.resolve(config.isTemplateTestingMode() ? "templates_test" : "templates").resolve(group);
    }

    /** Download-Name der Gruppe ("paper", "velocity", ...) oder "", wenn keiner bestimmbar ist. */
    public String source(String group) {
        String explicit = config.getGroupDownload(group);
        if (!explicit.isBlank()) {
            return explicit.toLowerCase(Locale.ROOT);
        }
        String software = String.valueOf(config.getSoftwareForGroup(group)).toLowerCase(Locale.ROOT);
        return SoftwareDownloader.SUPPORTED.contains(software) ? software : "";
    }

    private List<Path> templateJars(String group) throws IOException {
        List<Path> jars = new ArrayList<>();
        Path dir = templateDir(group);
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jar")) {
                stream.forEach(jars::add);
            }
        }
        return jars;
    }

    public boolean needsDownload(String group) {
        if (!config.isSoftwareAutoDownload() || !SafeNames.isSafe(group) || source(group).isBlank()
                || config.getGroupVersion(group).isBlank()) {
            return false;
        }
        Long failed = failedAt.get(group);
        if (failed != null && System.currentTimeMillis() - failed < RETRY_AFTER_FAILURE_MS) {
            return false;
        }
        try {
            return templateJars(group).isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Installiert im Hintergrund; gleichzeitige Aufrufe fuer dieselbe Gruppe teilen sich einen Download.
     *
     * @param replace auch dann, wenn schon ein Jar da ist (Update); das alte wird gesichert
     */
    public CompletableFuture<String> install(String group, boolean replace) {
        return running.computeIfAbsent(group, key -> CompletableFuture.supplyAsync(() -> {
            try {
                String result = installNow(group, replace);
                failedAt.remove(group);
                return result;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("abgebrochen");
            } catch (IOException | RuntimeException e) {
                failedAt.put(group, System.currentTimeMillis());
                CentralLogger.warn("Software", "Download fuer " + group + " fehlgeschlagen: " + e.getMessage());
                throw new IllegalStateException(e.getMessage(), e);
            }
        }, executor).whenComplete((result, error) -> executor.execute(() -> running.remove(key))));
    }

    String installNow(String group, boolean replace) throws IOException, InterruptedException {
        if (!SafeNames.isSafe(group)) {
            throw new IOException("Ungueltiger Gruppenname: " + group);
        }
        String source = source(group);
        if (source.isBlank()) {
            throw new IOException("Fuer " + group + " ist keine Quelle bekannt - ServerGroup." + group + ".Download setzen ("
                    + SoftwareDownloader.SUPPORTED + ")");
        }
        List<Path> existing = templateJars(group);
        if (!existing.isEmpty() && !replace) {
            return group + " hat schon ein Jar (" + existing.get(0).getFileName() + ")";
        }
        SoftwareDownloader.Artifact artifact = downloader.resolve(source, config.getGroupVersion(group));
        Path cached = downloader.download(artifact, root.resolve("software-cache"));

        ServerSoftware software = ServerSoftware.resolve(config.getSoftwareForGroup(group), group);
        String fileName = software.jarAliases().contains(source + ".jar") ? source + ".jar" : software.primaryJarName();
        Path target = templateDir(group).resolve(fileName);
        Files.createDirectories(target.getParent());
        // Alte Server-Jars sichern und entfernen, sonst startete womoeglich weiter das alte.
        for (Path jar : existing) {
            if (software.jarAliases().contains(jar.getFileName().toString().toLowerCase(Locale.ROOT))) {
                Path backup = root.resolve("templates_versions").resolve("software").resolve(group)
                        .resolve(System.currentTimeMillis() + "-" + jar.getFileName());
                Files.createDirectories(backup.getParent());
                Files.move(jar, backup, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Path temp = target.resolveSibling(fileName + ".part");
        Files.copy(cached, temp, StandardCopyOption.REPLACE_EXISTING);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        remember(group, artifact);
        String message = source + " " + artifact.version() + " (" + artifact.build() + ") in Template " + group + "/" + fileName
                + (artifact.checksum() == null ? " - Quelle liefert keine Pruefsumme" : "");
        CentralLogger.info("Software", message);
        return message;
    }

    private Path stateFile() {
        return root.resolve("data").resolve("software.json");
    }

    private synchronized void remember(String group, SoftwareDownloader.Artifact artifact) {
        try {
            JsonObject state = readState();
            JsonObject entry = new JsonObject();
            entry.addProperty("software", artifact.software());
            entry.addProperty("version", artifact.version());
            entry.addProperty("build", artifact.build());
            entry.addProperty("installedAt", System.currentTimeMillis());
            state.add(group, entry);
            Files.createDirectories(stateFile().getParent());
            Files.writeString(stateFile(), new GsonBuilder().setPrettyPrinting().create().toJson(state), StandardCharsets.UTF_8);
        } catch (IOException e) {
            CentralLogger.warn("Software", "Stand nicht gespeichert: " + e.getMessage());
        }
    }

    private JsonObject readState() {
        try {
            if (Files.isRegularFile(stateFile())) {
                return JsonParser.parseString(Files.readString(stateFile(), StandardCharsets.UTF_8)).getAsJsonObject();
            }
        } catch (IOException | RuntimeException e) {
            CentralLogger.warn("Software", "data/software.json nicht lesbar: " + e.getMessage());
        }
        return new JsonObject();
    }

    /** Je Gruppe: Quelle, gewuenschte Version, was installiert wurde und ob gerade geladen wird. */
    public List<Map<String, Object>> status() {
        JsonObject state = readState();
        List<Map<String, Object>> result = new ArrayList<>();
        for (String group : config.getAllServerGroups()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("group", group);
            entry.put("source", source(group));
            entry.put("version", config.getGroupVersion(group));
            try {
                entry.put("jars", templateJars(group).stream().map(p -> p.getFileName().toString()).toList());
            } catch (IOException e) {
                entry.put("jars", List.of());
            }
            String installed = "";
            if (state.has(group)) {
                JsonObject value = state.getAsJsonObject(group);
                installed = value.get("software").getAsString() + " " + value.get("version").getAsString()
                        + " (" + value.get("build").getAsString() + ")";
            }
            entry.put("installed", installed);
            entry.put("downloading", running.containsKey(group));
            result.add(entry);
        }
        return result;
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}

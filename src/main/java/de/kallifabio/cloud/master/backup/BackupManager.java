package de.kallifabio.cloud.master.backup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.events.EventTimelineService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Backups der Cloud-Daten, einzelner Templates und der Welten einzelner Server.
 *
 * Jedes Archiv enthaelt ein {@code manifest.json}. Daran erkennt der Restore, was zurueck an welchen Ort
 * gehoert. Ein echter Restore ("apply") legt vorher eine Sicherheitskopie des ueberschriebenen Zustands unter
 * {@code restore_safety/<zeit>/} an und verweigert Welten laufender Server.
 *
 * Wie der Datei-Browser arbeitet das auf dem Dateisystem des Masters ({@code templates/}, {@code servers/}).
 */
public final class BackupManager {

    public static final String SCOPE_FULL = "full";
    public static final String SCOPE_TEMPLATES = "templates";
    public static final String SCOPE_WORLDS = "worlds";

    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String MANIFEST = "manifest.json";
    private static final Set<String> WORLD_SKIP_FILES = Set.of("session.lock");

    private final EventTimelineService events;
    private final Predicate<String> serverRunning;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    public BackupManager(EventTimelineService events) {
        this(events, name -> false);
    }

    public BackupManager(EventTimelineService events, Predicate<String> serverRunning) {
        this.events = events;
        this.serverRunning = serverRunning == null ? name -> false : serverRunning;
    }

    // ------------------------------------------------------------------ create

    public Map<String, Object> createBackup(String name, boolean includeLogs) {
        return createBackup(SCOPE_FULL, null, null, name, includeLogs);
    }

    /**
     * @param scope  full | templates | worlds
     * @param group  bei templates optional (nur diese Gruppe), bei worlds Pflicht
     * @param server bei worlds Pflicht
     */
    public Map<String, Object> createBackup(String scope, String group, String server, String name, boolean includeLogs) {
        String normalizedScope = scope == null || scope.isBlank() ? SCOPE_FULL : scope.toLowerCase();
        String safeName = safe(name == null || name.isBlank() ? "manual" : name);
        Path target = Path.of("backups", FORMAT.format(LocalDateTime.now()) + "-" + normalizedScope + "-" + safeName + ".zip");
        List<Map<String, String>> items = new ArrayList<>();
        try {
            Files.createDirectories(target.getParent());
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
                switch (normalizedScope) {
                    case SCOPE_FULL -> addFull(zip, includeLogs, items);
                    case SCOPE_TEMPLATES -> addTemplates(zip, group, items);
                    case SCOPE_WORLDS -> addWorlds(zip, group, server, items);
                    default -> throw new IllegalArgumentException("Unknown scope: " + scope + " (full|templates|worlds)");
                }
                Map<String, Object> manifest = new LinkedHashMap<>();
                manifest.put("version", 1);
                manifest.put("scope", normalizedScope);
                manifest.put("createdAt", System.currentTimeMillis());
                manifest.put("items", items);
                zip.putNextEntry(new ZipEntry(MANIFEST));
                zip.write(gson.toJson(manifest).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            Map<String, Object> result = backupFileToMap(target);
            events.publish("BACKUP_CREATED", "backup", "INFO",
                    "Backup created: " + target, Map.of("path", target.toString(), "scope", normalizedScope));
            return result;
        } catch (IOException e) {
            deleteQuietly(target);
            CentralLogger.error("Backup", "Backup failed", e);
            throw new IllegalStateException("Backup failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteQuietly(target);
            throw e;
        }
    }

    private void addFull(ZipOutputStream zip, boolean includeLogs, List<Map<String, String>> items) throws IOException {
        addPath(zip, Path.of("config"), "config", null);
        addPath(zip, Path.of("templates"), "templates", null);
        addPath(zip, Path.of("templates_backup"), "templates_backup", null);
        addPath(zip, Path.of("templates_test"), "templates_test", null);
        addPath(zip, Path.of("data"), "data", null);
        if (includeLogs) {
            addPath(zip, Path.of("logs"), "logs", null);
        } else {
            addPath(zip, Path.of("logs", "incidents"), "logs/incidents", null);
        }
        for (String top : List.of("config", "templates", "templates_backup", "templates_test", "data")) {
            if (Files.exists(Path.of(top))) {
                items.add(item("DIRECTORY", top, null, null));
            }
        }
        if (Files.isDirectory(Path.of("templates"))) {
            try (Stream<Path> groups = Files.list(Path.of("templates"))) {
                groups.filter(Files::isDirectory).forEach(p ->
                        items.add(item("TEMPLATE", "templates/" + p.getFileName(), p.getFileName().toString(), null)));
            }
        }
    }

    private void addTemplates(ZipOutputStream zip, String group, List<Map<String, String>> items) throws IOException {
        Path root = Path.of("templates");
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("No templates directory found");
        }
        List<Path> groups;
        if (group == null || group.isBlank()) {
            try (Stream<Path> stream = Files.list(root)) {
                groups = stream.filter(Files::isDirectory).toList();
            }
        } else {
            Path one = safeChild(root, group);
            if (!Files.isDirectory(one)) {
                throw new IllegalArgumentException("Template not found: " + group);
            }
            groups = List.of(one);
        }
        for (Path templateDir : groups) {
            String groupName = templateDir.getFileName().toString();
            addPath(zip, templateDir, "templates/" + groupName, null);
            items.add(item("TEMPLATE", "templates/" + groupName, groupName, null));
        }
        if (items.isEmpty()) {
            throw new IllegalArgumentException("Nothing to back up");
        }
    }

    private void addWorlds(ZipOutputStream zip, String group, String server, List<Map<String, String>> items) throws IOException {
        if (group == null || group.isBlank() || server == null || server.isBlank()) {
            throw new IllegalArgumentException("group and server are required for world backups");
        }
        Path serverDir = safeChild(safeChild(Path.of("servers"), group), server);
        if (!Files.isDirectory(serverDir)) {
            throw new IllegalArgumentException("Server directory not found: " + group + "/" + server);
        }
        List<Path> worlds = findWorldDirectories(serverDir);
        if (worlds.isEmpty()) {
            throw new IllegalArgumentException("No world found in " + group + "/" + server);
        }
        for (Path world : worlds) {
            String worldName = world.getFileName().toString();
            String rootName = "worlds/" + group + "/" + server + "/" + worldName;
            addPath(zip, world, rootName, WORLD_SKIP_FILES);
            items.add(item("WORLD", rootName, group, server + "|" + worldName));
        }
    }

    // ------------------------------------------------------------------ list / delete / prune

    public List<Map<String, Object>> listBackups(int limit) {
        Path dir = Path.of("backups");
        if (!Files.exists(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(path -> path.getFileName().toString().endsWith(".zip"))
                    .sorted(Comparator.reverseOrder())
                    .limit(Math.max(1, limit))
                    .map(this::backupFileToMap)
                    .toList();
        } catch (IOException e) {
            CentralLogger.warn("Backup", "Failed to list backups: " + e.getMessage());
            return List.of();
        }
    }

    public boolean deleteBackup(String backupName) {
        Path file = resolveBackup(backupName);
        try {
            boolean deleted = Files.deleteIfExists(file);
            if (deleted) {
                events.publish("BACKUP_DELETED", "backup", "INFO", "Backup deleted: " + file, Map.of("path", file.toString()));
            }
            return deleted;
        } catch (IOException e) {
            throw new IllegalStateException("Delete failed: " + e.getMessage(), e);
        }
    }

    /** Behaelt die neuesten {@code keepLast} Archive und loescht den Rest. Gibt die Anzahl geloeschter Archive zurueck. */
    public int pruneBackups(int keepLast) {
        if (keepLast <= 0) {
            return 0;
        }
        Path dir = Path.of("backups");
        if (!Files.exists(dir)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> all = stream.filter(p -> p.getFileName().toString().endsWith(".zip"))
                    .sorted(Comparator.reverseOrder()).toList();
            for (int i = keepLast; i < all.size(); i++) {
                Files.deleteIfExists(all.get(i));
                removed++;
            }
        } catch (IOException e) {
            CentralLogger.warn("Backup", "Prune failed: " + e.getMessage());
        }
        if (removed > 0) {
            events.publish("BACKUP_PRUNED", "backup", "INFO", "Pruned " + removed + " old backups", Map.of("removed", removed));
        }
        return removed;
    }

    // ------------------------------------------------------------------ restore

    public Map<String, Object> restoreToStaging(String backupName) {
        Path source = resolveBackup(backupName);
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("Backup not found: " + backupName);
        }
        Path target = Path.of("restore_staging", source.getFileName().toString().replace(".zip", ""));
        try {
            extract(source, target);
            events.publish("BACKUP_RESTORED_STAGING", "backup", "INFO",
                    "Backup extracted to staging: " + target, Map.of("backup", source.toString(), "target", target.toString()));
            return Map.of("backup", source.toString(), "stagingPath", target.toString());
        } catch (IOException e) {
            throw new IllegalStateException("Restore staging failed: " + e.getMessage(), e);
        }
    }

    /**
     * Spielt Templates und Welten aus dem Backup zurueck. Config/Daten eines Voll-Backups werden bewusst nicht
     * automatisch ueberschrieben (dafuer das Staging-Verzeichnis nutzen).
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> restoreApply(String backupName) {
        Path source = resolveBackup(backupName);
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("Backup not found: " + backupName);
        }
        Map<String, Object> manifest = readManifest(source);
        if (manifest == null) {
            throw new IllegalArgumentException("Backup has no manifest.json (old format) - use restore-staging instead");
        }
        List<Map<String, String>> items = (List<Map<String, String>>) (List<?>) manifest.get("items");
        List<Path[]> plan = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Path staging = Path.of("restore_staging", source.getFileName().toString().replace(".zip", "") + "-apply");
        try {
            deleteRecursive(staging);
            extract(source, staging);

            for (Map<String, String> item : items) {
                String type = item.get("type");
                String path = item.get("path");
                if ("TEMPLATE".equals(type)) {
                    plan.add(new Path[]{staging.resolve(path), safeChild(Path.of("templates"), item.get("group"))});
                } else if ("WORLD".equals(type)) {
                    String[] serverAndWorld = item.get("extra").split("\\|", 2);
                    String serverName = serverAndWorld[0];
                    if (serverRunning.test(serverName)) {
                        throw new IllegalStateException("Server " + serverName + " is running - stop it before restoring its world");
                    }
                    Path serverDir = safeChild(safeChild(Path.of("servers"), item.get("group")), serverName);
                    plan.add(new Path[]{staging.resolve(path), safeChild(serverDir, serverAndWorld[1])});
                } else {
                    skipped.add(path);
                }
            }
            if (plan.isEmpty()) {
                throw new IllegalArgumentException("Backup contains nothing that can be applied automatically");
            }

            Path safety = Path.of("restore_safety", FORMAT.format(LocalDateTime.now()));
            List<String> restored = new ArrayList<>();
            for (Path[] step : plan) {
                Path from = step[0];
                Path to = step[1];
                if (Files.exists(to)) {
                    Path backupOfCurrent = safety.resolve(to.toString().replace('\\', '/').replaceAll("^[./]+", ""));
                    Files.createDirectories(backupOfCurrent.getParent());
                    moveOrCopy(to, backupOfCurrent);
                }
                Files.createDirectories(to.getParent());
                copyRecursive(from, to);
                restored.add(to.toString());
            }
            deleteRecursive(staging);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("backup", source.getFileName().toString());
            result.put("scope", manifest.get("scope"));
            result.put("restored", restored);
            result.put("skipped", skipped);
            result.put("safetyCopy", Files.exists(safety) ? safety.toString() : null);
            events.publish("BACKUP_RESTORED", "backup", "WARNING",
                    "Backup applied: " + source.getFileName(), Map.of("restored", restored, "safetyCopy", String.valueOf(result.get("safetyCopy"))));
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("Restore failed: " + e.getMessage(), e);
        }
    }

    /**
     * Group und Server der ersten Welt in einem Worlds-Backup, oder leer, wenn es kein Worlds-Backup ist.
     */
    @SuppressWarnings("unchecked")
    public java.util.Optional<String[]> worldTarget(String backupName) {
        Path source = resolveBackup(backupName);
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("Backup not found: " + backupName);
        }
        Map<String, Object> manifest = readManifest(source);
        if (manifest == null || !SCOPE_WORLDS.equals(manifest.get("scope"))) {
            return java.util.Optional.empty();
        }
        for (Map<String, String> item : (List<Map<String, String>>) (List<?>) manifest.get("items")) {
            if ("WORLD".equals(item.get("type")) && item.get("extra") != null) {
                return java.util.Optional.of(new String[]{item.get("group"), item.get("extra").split("\\|", 2)[0]});
            }
        }
        return java.util.Optional.empty();
    }

    /** Nimmt ein vom Wrapper hochgeladenes Worlds-Archiv entgegen und prueft das Manifest. Gibt den Dateinamen zurueck. */
    public String importWorldsArchive(java.io.InputStream in, String group, String server) throws IOException {
        String name = FORMAT.format(LocalDateTime.now()) + "-worlds-" + safe(group) + "-" + safe(server) + ".zip";
        Path target = Path.of("backups", name);
        Files.createDirectories(target.getParent());
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        Map<String, Object> manifest = readManifest(target);
        if (manifest == null || !SCOPE_WORLDS.equals(manifest.get("scope"))) {
            Files.deleteIfExists(target);
            throw new IllegalArgumentException("Uploaded archive is not a valid worlds backup");
        }
        events.publish("BACKUP_CREATED", "backup", "INFO", "Remote world backup stored: " + target,
                Map.of("path", target.toString(), "scope", SCOPE_WORLDS));
        return name;
    }

    public Path archivePath(String backupName) {
        return resolveBackup(backupName);
    }

    // ------------------------------------------------------------------ helpers

    private Path resolveBackup(String backupName) {
        if (backupName == null || backupName.isBlank()) {
            throw new IllegalArgumentException("backupName required");
        }
        return Path.of("backups", Path.of(backupName).getFileName().toString());
    }

    private void extract(Path zipFile, Path target) throws IOException {
        Files.createDirectories(target);
        Path normalizedTarget = target.toAbsolutePath().normalize();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path resolved = normalizedTarget.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(normalizedTarget)) {
                    throw new IOException("Unsafe zip entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Files.createDirectories(resolved.getParent());
                    Files.copy(zip, resolved, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readManifest(Path zipFile) {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            ZipEntry entry = zip.getEntry(MANIFEST);
            if (entry == null) {
                return null;
            }
            try (var in = zip.getInputStream(entry)) {
                return gson.fromJson(new String(in.readAllBytes(), StandardCharsets.UTF_8), Map.class);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private List<Path> findWorldDirectories(Path serverDir) throws IOException {
        return WorldArchive.findWorlds(serverDir);
    }

    private void addPath(ZipOutputStream zip, Path source, String rootName, Set<String> skipFileNames) throws IOException {
        if (!Files.exists(source)) {
            return;
        }
        Set<String> excluded = Set.of("backups", "restore_staging", "restore_safety");
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(source)) {
            paths = stream.toList();
        }
        for (Path path : paths) {
            if (path.equals(source)) {
                continue;
            }
            String fileName = path.getFileName().toString();
            if (excluded.contains(fileName) || (skipFileNames != null && skipFileNames.contains(fileName))) {
                continue;
            }
            String entryName = rootName + "/" + source.relativize(path).toString().replace('\\', '/');
            if (Files.isDirectory(path)) {
                zip.putNextEntry(new ZipEntry(entryName + "/"));
                zip.closeEntry();
            } else {
                zip.putNextEntry(new ZipEntry(entryName));
                try {
                    Files.copy(path, zip);
                } catch (IOException locked) {
                    // Eine vom Server gesperrte Datei soll das ganze Backup nicht abbrechen.
                    CentralLogger.warn("Backup", "Skipped unreadable file " + path + ": " + locked.getMessage());
                }
                zip.closeEntry();
            }
        }
    }

    private Map<String, Object> backupFileToMap(Path path) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", path.getFileName().toString());
        map.put("path", path.toString());
        try {
            map.put("size", Files.size(path));
            map.put("modified", Files.getLastModifiedTime(path).toMillis());
        } catch (IOException ignored) {
        }
        Map<String, Object> manifest = readManifest(path);
        map.put("scope", manifest == null ? "legacy" : manifest.get("scope"));
        map.put("restorable", manifest != null);
        return map;
    }

    private Map<String, String> item(String type, String path, String group, String extra) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("path", path);
        if (group != null) {
            item.put("group", group);
        }
        if (extra != null) {
            item.put("extra", extra);
        }
        return item;
    }

    private Path safeChild(Path parent, String child) {
        if (child == null || child.isBlank() || child.contains("..") || child.contains("/") || child.contains("\\")) {
            throw new IllegalArgumentException("Invalid path segment: " + child);
        }
        return parent.resolve(child);
    }

    private void copyRecursive(Path source, Path target) throws IOException {
        try (Stream<Path> stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                Path dest = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void moveOrCopy(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException moveFailed) {
            copyRecursive(from, to);
            deleteRecursive(from);
        }
    }

    private void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(path)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private String safe(String value) {
        return value.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}

package de.kallifabio.cloud.master.backup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.OutputStream;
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
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Packen und Zurueckspielen der Welten eines einzelnen Servers im selben Archivformat wie
 * {@link BackupManager} (Scope {@code worlds}). Wird vom Wrapper benutzt, wenn der Server nicht auf dem
 * Rechner des Masters laeuft: der Wrapper packt lokal und laedt das Archiv zum Master hoch.
 */
public final class WorldArchive {

    private static final Set<String> SKIP_FILES = Set.of("session.lock");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private WorldArchive() {
    }

    /**
     * Alle Unterordner, die eine Minecraft-Welt sind. Eine frisch erzeugte Welt auf einem laufenden Paper-Server hat
     * oft noch keine level.dat (sie wird erst beim ersten Speichern geschrieben), erkennbar ist sie dann an
     * region/, DIM-1 oder DIM1.
     */
    public static List<Path> findWorlds(Path serverDir) throws IOException {
        try (Stream<Path> stream = Files.list(serverDir)) {
            return stream.filter(Files::isDirectory).filter(WorldArchive::isWorld).sorted().toList();
        }
    }

    static boolean isWorld(Path dir) {
        return Files.exists(dir.resolve("level.dat")) || Files.isDirectory(dir.resolve("region"))
                || Files.isDirectory(dir.resolve("DIM-1")) || Files.isDirectory(dir.resolve("DIM1"));
    }

    public static void writeWorldsBackup(Path serverDir, String group, String server, OutputStream out) throws IOException {
        List<Path> worlds = findWorlds(serverDir);
        if (worlds.isEmpty()) {
            throw new IOException("No world found in " + group + "/" + server);
        }
        List<Map<String, String>> items = new ArrayList<>();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Path world : worlds) {
                String worldName = world.getFileName().toString();
                String root = "worlds/" + group + "/" + server + "/" + worldName;
                try (Stream<Path> files = Files.walk(world)) {
                    for (Path path : files.sorted().toList()) {
                        if (path.equals(world) || SKIP_FILES.contains(path.getFileName().toString())) {
                            continue;
                        }
                        String entry = root + "/" + world.relativize(path).toString().replace('\\', '/');
                        if (Files.isDirectory(path)) {
                            zip.putNextEntry(new ZipEntry(entry + "/"));
                            zip.closeEntry();
                        } else {
                            zip.putNextEntry(new ZipEntry(entry));
                            try {
                                Files.copy(path, zip);
                            } catch (IOException locked) {
                                // von einem laufenden Server gesperrte Datei: Backup nicht abbrechen
                            }
                            zip.closeEntry();
                        }
                    }
                }
                Map<String, String> item = new LinkedHashMap<>();
                item.put("type", "WORLD");
                item.put("path", root);
                item.put("group", group);
                item.put("extra", server + "|" + worldName);
                items.add(item);
            }
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("version", 1);
            manifest.put("scope", BackupManager.SCOPE_WORLDS);
            manifest.put("createdAt", System.currentTimeMillis());
            manifest.put("items", items);
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    /**
     * Spielt die Welten aus einem Worlds-Archiv in {@code serversRoot/<gruppe>/<server>/<welt>} zurueck. Vorher
     * wird der bestehende Stand nach {@code safetyRoot/<zeit>/} verschoben. Laeuft der Server noch, bricht es ab.
     *
     * @return die wiederhergestellten Verzeichnisse
     */
    @SuppressWarnings("unchecked")
    public static List<String> restoreWorlds(Path zipFile, Path serversRoot, Path safetyRoot, Path stagingRoot,
                                             Predicate<String> serverRunning) throws IOException {
        Path staging = stagingRoot.resolve("world-restore-" + System.nanoTime());
        Files.createDirectories(staging);
        try {
            Path normalized = staging.toAbsolutePath().normalize();
            Map<String, Object> manifest = null;
            try (var in = Files.newInputStream(zipFile); ZipInputStream zip = new ZipInputStream(in)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    Path resolved = normalized.resolve(entry.getName()).normalize();
                    if (!resolved.startsWith(normalized)) {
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
            Path manifestFile = staging.resolve("manifest.json");
            if (Files.isRegularFile(manifestFile)) {
                manifest = GSON.fromJson(Files.readString(manifestFile, StandardCharsets.UTF_8), Map.class);
            }
            if (manifest == null || !BackupManager.SCOPE_WORLDS.equals(manifest.get("scope"))) {
                throw new IOException("Not a worlds backup");
            }
            List<Map<String, String>> items = (List<Map<String, String>>) (List<?>) manifest.get("items");
            Path safety = safetyRoot.resolve(LocalDateTime.now().format(STAMP));
            List<String> restored = new ArrayList<>();
            for (Map<String, String> item : items) {
                String[] serverAndWorld = item.get("extra").split("\\|", 2);
                String group = segment(item.get("group"));
                String server = segment(serverAndWorld[0]);
                String world = segment(serverAndWorld[1]);
                if (serverRunning.test(server)) {
                    throw new IllegalStateException("Server " + server + " is running - stop it before restoring its world");
                }
                Path from = staging.resolve(item.get("path"));
                Path to = serversRoot.resolve(group).resolve(server).resolve(world);
                if (Files.exists(to)) {
                    Path saved = safety.resolve(group).resolve(server).resolve(world);
                    Files.createDirectories(saved.getParent());
                    moveOrCopy(to, saved);
                }
                Files.createDirectories(to.getParent());
                copy(from, to);
                restored.add(to.toString());
            }
            return restored;
        } finally {
            delete(staging);
        }
    }

    private static String segment(String value) {
        if (value == null || value.isBlank() || value.contains("..") || value.contains("/") || value.contains("\\")) {
            throw new IllegalArgumentException("Invalid path segment: " + value);
        }
        return value;
    }

    private static void moveOrCopy(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            copy(from, to);
            delete(from);
        }
    }

    private static void copy(Path source, Path target) throws IOException {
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

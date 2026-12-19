package de.kallifabio.cloud.module.builtin.storage;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import de.kallifabio.cloud.libs.SafeNames;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Abgleich zwischen {@code templates/} und einem {@link RemoteStore}.
 *
 * Aufbau im Speicher: {@code <template>/<sha256>.zip} und {@code <template>/manifest.json}. Das Manifest wird
 * zuletzt geschrieben, ein Leser sieht also immer einen vollstaendigen Stand. Ein Pull entpackt neben
 * {@code templates/} und tauscht dann per Umbenennen; der alte Stand landet in {@code templates_versions/}.
 */
public final class TemplateStorageSync {

    public static final String ALL = "all";
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Gson GSON = new Gson();

    public record Result(String template, String status, String message) {
        public boolean failed() {
            return "error".equals(status);
        }
    }

    /** Eine Klasse statt Record: Gson 2.8 kann Records nicht lesen. */
    private static final class Manifest {
        private int version;
        private String template;
        private String sha256;
        private String contentSha256;
        private long size;
        private long createdAt;

        Manifest() {
        }

        Manifest(String template, String sha256, String contentSha256, long size) {
            this.version = 1;
            this.template = template;
            this.sha256 = sha256;
            this.contentSha256 = contentSha256;
            this.size = size;
            this.createdAt = System.currentTimeMillis();
        }

        String archiveKey() {
            return template + "/" + sha256 + ".zip";
        }
    }

    private static final class State {
        String target;
        Map<String, String> templates = new LinkedHashMap<>();
    }

    private interface Action {
        Result run(String template) throws IOException;
    }

    private final Path templates;
    private final Path versions;
    private final Path work;
    private final Path stateFile;

    /** @param root Arbeitsverzeichnis der Cloud */
    public TemplateStorageSync(Path root) {
        this.templates = root.resolve("templates");
        this.versions = root.resolve("templates_versions");
        this.work = root.resolve("template_storage_tmp");
        this.stateFile = root.resolve("data").resolve("template-storage-state.json");
    }

    // ------------------------------------------------------------------ queries

    /** Lokale und entfernte Templates mit Stand. */
    public synchronized List<Map<String, Object>> list(RemoteStore store, String target) throws IOException {
        List<String> local = localTemplates();
        List<String> remote = remoteTemplates(store);
        TreeSet<String> names = new TreeSet<>(local);
        names.addAll(remote);
        State state = loadState(target);
        List<Map<String, Object>> result = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("template", name);
            item.put("local", local.contains(name));
            item.put("remote", remote.contains(name));
            if (remote.contains(name)) {
                try {
                    Manifest manifest = manifest(store, name).orElseThrow(() -> new IOException("manifest disappeared"));
                    item.put("remoteUpdatedAt", manifest.createdAt);
                    item.put("size", manifest.size);
                    item.put("remoteChanged", !manifest.contentSha256.equals(state.templates.get(name)));
                } catch (IOException e) {
                    item.put("error", e.getMessage());
                }
            }
            result.add(item);
        }
        return result;
    }

    private List<String> localTemplates() throws IOException {
        if (!Files.isDirectory(templates)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(templates)) {
            return stream.filter(Files::isDirectory).map(path -> path.getFileName().toString())
                    .filter(TemplateStorageSync::isTemplateName).sorted().toList();
        }
    }

    private static List<String> remoteTemplates(RemoteStore store) throws IOException {
        return store.listTemplates().stream().filter(TemplateStorageSync::isTemplateName).sorted().toList();
    }

    /** Sichere Namen; "all" ist das Schluesselwort, ein Punkt am Ende faellt unter Windows weg. */
    static boolean isTemplateName(String name) {
        return SafeNames.isSafe(name) && !name.endsWith(".") && !ALL.equalsIgnoreCase(name);
    }

    // ------------------------------------------------------------------ push / pull

    public synchronized List<Result> push(RemoteStore store, String target, String template) throws IOException {
        List<String> names = ALL.equalsIgnoreCase(template) ? localTemplates() : List.of(require(template));
        return run(names, name -> pushOne(store, target, name));
    }

    public synchronized List<Result> pull(RemoteStore store, String target, String template) throws IOException {
        recover();
        List<String> names = ALL.equalsIgnoreCase(template) ? remoteTemplates(store) : List.of(require(template));
        return run(names, name -> pullOne(store, target, name));
    }

    private static String require(String template) {
        if (!isTemplateName(template)) {
            throw new IllegalArgumentException("Invalid template name: " + template);
        }
        return template;
    }

    /** Ein fehlerhaftes Template haelt die anderen nicht auf. */
    private static List<Result> run(List<String> names, Action action) {
        List<Result> results = new ArrayList<>();
        for (String name : names) {
            try {
                results.add(action.run(name));
            } catch (IOException | RuntimeException e) {
                String message = e.getMessage();
                results.add(new Result(name, "error", e.getClass() == IOException.class
                        ? message : e.getClass().getSimpleName() + ": " + message));
            }
        }
        return results;
    }

    private Result pushOne(RemoteStore store, String target, String name) throws IOException {
        Path directory = templates.resolve(name);
        if (!Files.isDirectory(directory)) {
            throw new IOException("No local template");
        }
        Optional<Manifest> previous;
        try {
            previous = manifest(store, name);
        } catch (InvalidManifestException broken) {
            previous = Optional.empty(); // ein kaputtes Manifest wird durch den Push repariert
        }
        String local = TemplateArchive.contentHash(directory);
        if (previous.isPresent() && previous.get().contentSha256.equals(local)
                && store.exists(previous.get().archiveKey())) {
            remember(target, name, local);
            return new Result(name, "unchanged", "storage already has this content");
        }

        Files.createDirectories(work);
        Path zip = work.resolve(name + "-" + UUID.randomUUID() + ".zip");
        Path manifestFile = work.resolve(name + "-" + UUID.randomUUID() + ".json");
        try {
            String content = TemplateArchive.write(directory, zip);
            Manifest manifest = new Manifest(name, TemplateArchive.sha256(zip), content, Files.size(zip));
            store.upload(manifest.archiveKey(), zip);
            Files.writeString(manifestFile, GSON.toJson(manifest), StandardCharsets.UTF_8);
            store.upload(name + "/manifest.json", manifestFile);
            remember(target, name, content);
            String note = "";
            if (previous.isPresent() && !previous.get().sha256.equals(manifest.sha256)) {
                try {
                    store.delete(previous.get().archiveKey());
                } catch (IOException e) {
                    note = " (old archive not deleted: " + e.getMessage() + ")";
                }
            }
            return new Result(name, "pushed", manifest.size + " bytes" + note);
        } finally {
            Files.deleteIfExists(zip);
            Files.deleteIfExists(manifestFile);
        }
    }

    private Result pullOne(RemoteStore store, String target, String name) throws IOException {
        Manifest manifest = manifest(store, name).orElseThrow(() -> new IOException("Not found in storage"));
        Path directory = templates.resolve(name);
        checkReplaceable(directory, name);
        if (Files.exists(directory)) {
            if (manifest.contentSha256.equals(loadState(target).templates.get(name))) {
                return new Result(name, "unchanged", "storage did not change");
            }
            if (manifest.contentSha256.equals(TemplateArchive.contentHash(directory))) {
                remember(target, name, manifest.contentSha256);
                return new Result(name, "unchanged", "local content is identical");
            }
        }

        Files.createDirectories(work);
        String id = name + "-" + UUID.randomUUID();
        Path zip = work.resolve(id + ".zip");
        Path staging = work.resolve(id);
        try {
            store.download(manifest.archiveKey(), zip);
            if (Files.size(zip) != manifest.size || !TemplateArchive.sha256(zip).equals(manifest.sha256)) {
                throw new IOException("Checksum mismatch, local template kept");
            }
            TemplateArchive.extract(zip, staging);
            String version = swap(staging, directory, name);
            remember(target, name, manifest.contentSha256);
            return new Result(name, "pulled",
                    version == null ? "new template" : "previous version: templates_versions/" + name + "/" + version);
        } finally {
            Files.deleteIfExists(zip);
            delete(staging);
        }
    }

    private void checkReplaceable(Path directory, String name) throws IOException {
        if (Files.isDirectory(templates)) {
            try (Stream<Path> stream = Files.list(templates)) {
                Optional<String> other = stream.map(path -> path.getFileName().toString())
                        .filter(existing -> existing.equalsIgnoreCase(name) && !existing.equals(name)).findFirst();
                if (other.isPresent()) {
                    throw new IOException("Local template " + other.get() + " differs only in case");
                }
            }
        }
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isOther()) {
            throw new IOException("Local template is a link or not a directory, not replaced");
        }
    }

    /** Setzt {@code staging} an die Stelle von {@code directory}. Gibt die Version des alten Stands zurueck. */
    private String swap(Path staging, Path directory, String name) throws IOException {
        Files.createDirectories(templates);
        if (!Files.exists(directory)) {
            rename(staging, directory);
            return null;
        }
        Path history = versions.resolve(name);
        Files.createDirectories(history);
        String stamp = LocalDateTime.now().format(STAMP);
        String version = stamp;
        for (int i = 1; Files.exists(history.resolve(version)); i++) {
            version = stamp + "-" + i;
        }
        Path previous = history.resolve(version);
        // Merker fuer den Fall, dass der Prozess zwischen den beiden Umbenennungen endet.
        Path marker = work.resolve(name + ".swap");
        Files.writeString(marker, version, StandardCharsets.UTF_8);
        try {
            rename(directory, previous);
            try {
                rename(staging, directory);
            } catch (IOException e) {
                rename(previous, directory);
                throw e;
            }
        } finally {
            if (Files.exists(directory)) {
                Files.deleteIfExists(marker);
            }
        }
        return version;
    }

    /** Nur atomar. Unter Windows sperren offene Dateien (z.B. Virenscanner) den Ordner kurz, daher Wiederholungen. */
    private static void rename(Path from, Path to) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException e) {
                if (attempt >= 5) {
                    throw new IOException("Cannot rename " + from + " (in use?): " + e.getClass().getSimpleName(), e);
                }
                try {
                    Thread.sleep(200L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Bringt nach einem Abbruch mitten im Tausch den alten Stand zurueck und raeumt Zwischendateien weg. */
    public synchronized void recover() throws IOException {
        if (!Files.isDirectory(work)) {
            return;
        }
        List<Path> leftovers;
        try (Stream<Path> stream = Files.list(work)) {
            leftovers = stream.toList();
        }
        for (Path path : leftovers) {
            String file = path.getFileName().toString();
            if (!file.endsWith(".swap")) {
                continue;
            }
            String name = file.substring(0, file.length() - ".swap".length());
            String version = Files.readString(path, StandardCharsets.UTF_8).trim();
            if (isTemplateName(name) && SafeNames.isSafe(version)) {
                Path directory = templates.resolve(name);
                Path previous = versions.resolve(name).resolve(version);
                if (!Files.exists(directory) && Files.isDirectory(previous)) {
                    Files.createDirectories(templates);
                    rename(previous, directory);
                }
            }
        }
        for (Path path : leftovers) {
            delete(path);
        }
    }

    // ------------------------------------------------------------------ manifest / state

    private static final class InvalidManifestException extends IOException {
        InvalidManifestException() {
            super("Invalid manifest");
        }
    }

    private static Optional<Manifest> manifest(RemoteStore store, String name) throws IOException {
        Optional<byte[]> data = store.read(name + "/manifest.json", MAX_MANIFEST_BYTES);
        if (data.isEmpty()) {
            return Optional.empty();
        }
        Manifest manifest;
        try {
            manifest = GSON.fromJson(new String(data.get(), StandardCharsets.UTF_8), Manifest.class);
        } catch (JsonParseException e) {
            throw new InvalidManifestException();
        }
        if (manifest == null || manifest.version != 1 || !name.equals(manifest.template)
                || manifest.sha256 == null || !manifest.sha256.matches("[0-9a-f]{64}")
                || manifest.contentSha256 == null || !manifest.contentSha256.matches("[0-9a-f]{64}")) {
            throw new InvalidManifestException();
        }
        return Optional.of(manifest);
    }

    private State loadState(String target) {
        try {
            if (Files.isRegularFile(stateFile)) {
                State state = GSON.fromJson(Files.readString(stateFile, StandardCharsets.UTF_8), State.class);
                if (state != null && state.templates != null && target.equals(state.target)) {
                    return state;
                }
            }
        } catch (IOException | JsonParseException ignored) {
            // ohne gemerkten Stand wird der Inhalt verglichen
        }
        State state = new State();
        state.target = target;
        return state;
    }

    private void remember(String target, String name, String contentHash) throws IOException {
        State state = loadState(target);
        state.templates.put(name, contentHash);
        Files.createDirectories(stateFile.getParent());
        Path temporary = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        Files.writeString(temporary, GSON.toJson(state), StandardCharsets.UTF_8);
        Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}

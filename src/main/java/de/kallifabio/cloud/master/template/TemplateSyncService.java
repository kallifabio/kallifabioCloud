package de.kallifabio.cloud.master.template;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Stellt Templates fuer Wrapper auf anderen Rechnern bereit (Multi-Node). Der Wrapper fragt zuerst den
 * Fingerabdruck ab und laedt das Archiv nur, wenn sich das Template geaendert hat.
 */
public final class TemplateSyncService {

    private static final long HASH_CACHE_MS = 15_000L;
    private static final java.util.regex.Pattern SAFE_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private record CachedHash(String hash, long computedAt) {
    }

    private final Map<String, CachedHash> cache = new ConcurrentHashMap<>();

    /** Nur diese beiden Wurzeln duerfen ausgeliefert werden. */
    public static Path rootFor(boolean testing) {
        return Path.of(testing ? "templates_test" : "templates");
    }

    public static boolean isSafeGroupName(String name) {
        return name != null && SAFE_NAME.matcher(name).matches() && !name.equals(".") && !name.equals("..");
    }

    /** Fingerabdruck ueber Pfad, Groesse und Aenderungszeit aller Dateien (ohne die Dateien selbst zu lesen). */
    public Optional<String> fingerprint(String group, boolean testing) throws IOException {
        Path dir = rootFor(testing).resolve(group);
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        String key = (testing ? "t:" : "p:") + group;
        CachedHash cached = cache.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.computedAt < HASH_CACHE_MS) {
            return Optional.of(cached.hash);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (Stream<Path> files = Files.walk(dir)) {
                List<Path> sorted = files.filter(Files::isRegularFile).sorted().toList();
                for (Path file : sorted) {
                    String line = dir.relativize(file).toString().replace('\\', '/') + "|" + Files.size(file) + "|"
                            + Files.getLastModifiedTime(file).toMillis() + "\n";
                    digest.update(line.getBytes(StandardCharsets.UTF_8));
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            cache.put(key, new CachedHash(hex.toString(), now));
            return Optional.of(hex.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Schreibt das Template als ZIP in den Stream (Pfade relativ zum Template-Ordner). */
    public void writeArchive(String group, boolean testing, OutputStream out) throws IOException {
        Path dir = rootFor(testing).resolve(group);
        if (!Files.isDirectory(dir)) {
            throw new IOException("Template not found: " + group);
        }
        try (ZipOutputStream zip = new ZipOutputStream(out); Stream<Path> files = Files.walk(dir)) {
            for (Path path : files.sorted().toList()) {
                if (path.equals(dir)) {
                    continue;
                }
                String name = dir.relativize(path).toString().replace('\\', '/');
                if (Files.isDirectory(path)) {
                    zip.putNextEntry(new ZipEntry(name + "/"));
                    zip.closeEntry();
                } else {
                    zip.putNextEntry(new ZipEntry(name));
                    Files.copy(path, zip);
                    zip.closeEntry();
                }
            }
        }
    }

    public void invalidate(String group) {
        cache.remove("p:" + group);
        cache.remove("t:" + group);
    }
}

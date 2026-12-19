package de.kallifabio.cloud.module.builtin.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Template als ZIP packen/entpacken. Der Inhalts-Hash haengt nur von Pfaden und Dateiinhalten ab. */
public final class TemplateArchive {

    /** Namen, die unter Windows auf ein Geraet statt auf eine Datei zeigen. */
    private static final Pattern DEVICE = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?");

    private TemplateArchive() {
    }

    /** Schreibt {@code directory} als ZIP und gibt den Inhalts-Hash der gepackten Daten zurueck. */
    static String write(Path directory, Path zipFile) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipFile))) {
            return walk(directory, zip);
        }
    }

    static String contentHash(Path directory) throws IOException {
        return walk(directory, null);
    }

    private static String walk(Path directory, ZipOutputStream zip) throws IOException {
        TreeMap<String, Path> entries = new TreeMap<>();
        // Verlinkte Unterordner gehoeren zum Template (sonst kaemen sie leer an).
        try (Stream<Path> paths = Files.walk(directory, FileVisitOption.FOLLOW_LINKS)) {
            paths.filter(path -> !path.equals(directory)).forEach(path -> entries.put(
                    directory.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/")
                            + (Files.isDirectory(path) ? "/" : ""), path));
        }
        MessageDigest total = digest();
        for (Map.Entry<String, Path> entry : entries.entrySet()) {
            String name = entry.getKey();
            checkEntryName(name);
            if (zip != null) {
                zip.putNextEntry(new ZipEntry(name));
            }
            total.update(name.getBytes(StandardCharsets.UTF_8));
            total.update((byte) 0);
            if (!name.endsWith("/")) {
                MessageDigest file = digest();
                try (InputStream in = new DigestInputStream(Files.newInputStream(entry.getValue()), file)) {
                    in.transferTo(zip != null ? zip : OutputStream.nullOutputStream());
                }
                total.update(file.digest());
            }
            if (zip != null) {
                zip.closeEntry();
            }
        }
        return HexFormat.of().formatHex(total.digest());
    }

    /** Entpackt in ein neues, leeres Verzeichnis. Kein Eintrag darf dieses Verzeichnis verlassen. */
    static void extract(Path zipFile, Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                checkEntryName(entry.getName());
                Path target = root.resolve(entry.getName()).normalize();
                if (!target.startsWith(root) || target.equals(root)) {
                    throw new IOException("Unsafe zip entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target); // ueberschreibt nie: doppelte Eintraege sind ein Fehler
                }
            }
        }
    }

    /** Relativer Pfad mit "/", ohne "..", Laufwerke, Datenstroeme oder Namen, die Windows umdeutet. */
    public static void checkEntryName(String name) throws IOException {
        String path = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.endsWith(".") || segment.endsWith(" ") || segment.indexOf('\\') >= 0
                    || segment.indexOf(':') >= 0 || segment.indexOf('\0') >= 0 || DEVICE.matcher(segment).matches()) {
                throw new IOException("Unsafe zip entry: " + name);
            }
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

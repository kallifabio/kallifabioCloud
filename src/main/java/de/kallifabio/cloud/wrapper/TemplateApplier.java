package de.kallifabio.cloud.wrapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Locale;
import java.util.stream.Stream;

/** Dateiregeln fuer Serververzeichnisse, getrennt vom Prozess-Code, damit sie testbar sind. */
final class TemplateApplier {

    private static final int KEPT_LOGS = 20;

    private TemplateApplier() {
    }

    /**
     * Aktualisiert einen STATISCHEN Server aus dem Template, ohne seine Daten zu zerstoeren: fehlende Dateien werden
     * ergaenzt, vorhandene nur ueberschrieben, wenn es JARs sind (Server-Software und Plugins). Welten, Configs und
     * Plugin-Daten bleiben so, wie der Server sie hinterlassen hat.
     */
    static void updateStatic(Path templateDir, Path serverDir) throws IOException {
        try (Stream<Path> stream = Files.walk(templateDir)) {
            for (Path source : stream.toList()) {
                Path target = serverDir.resolve(templateDir.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else if (!Files.exists(target)
                        || source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * Sichert {@code logs/latest.log} eines dynamischen Servers, bevor sein Ordner geleert wird - sonst ist nach einem
     * Absturz nicht mehr feststellbar, warum. Es bleiben die letzten {@value #KEPT_LOGS} Logs je Server.
     */
    static void keepLog(Path serverDir, Path archiveRoot, String serverName) throws IOException {
        Path log = serverDir.resolve("logs").resolve("latest.log");
        if (!Files.isRegularFile(log)) {
            return;
        }
        Path archive = archiveRoot.resolve(serverName);
        Files.createDirectories(archive);
        Files.copy(log, archive.resolve(System.currentTimeMillis() + ".log"), StandardCopyOption.REPLACE_EXISTING);
        try (Stream<Path> stream = Files.list(archive)) {
            for (Path old : stream.sorted(Comparator.reverseOrder()).skip(KEPT_LOGS).toList()) {
                Files.deleteIfExists(old);
            }
        }
    }
}

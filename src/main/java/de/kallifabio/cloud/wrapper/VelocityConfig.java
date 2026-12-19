package de.kallifabio.cloud.wrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Erkennt Velocity und schreibt dessen {@code velocity.toml}. Backends bleiben im BungeeCord-Modus, deshalb
 * "legacy"-Forwarding. Die Server selbst traegt das Cloud-Plugin zur Laufzeit ein, {@code [servers]} bleibt leer.
 */
final class VelocityConfig {

    private VelocityConfig() {
    }

    /** Am Inhalt erkannt, nicht am Dateinamen: die Cloud benennt Proxy-Jars einheitlich um. */
    static boolean isVelocity(Path serverDir, String configuredSoftware) {
        if (configuredSoftware != null && configuredSoftware.toLowerCase().contains("velocity")) {
            return true;
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(serverDir, "*.jar")) {
            for (Path jar : jars) {
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    if (zip.getEntry("com/velocitypowered/proxy/Velocity.class") != null) {
                        return true;
                    }
                } catch (IOException ignored) {
                    // defekte oder gesperrte Datei: die naechste pruefen
                }
            }
        } catch (IOException e) {
            return false;
        }
        return false;
    }

    /** Legt die Datei an oder passt nur die Werte an, die die Cloud bestimmt. Eigene Einstellungen bleiben. */
    static void write(Path serverDir, String bindHost, int port, boolean onlineMode, int maxPlayers) throws IOException {
        Path file = serverDir.resolve("velocity.toml");
        Map<String, String> managed = new LinkedHashMap<>();
        managed.put("bind", "\"" + bindHost + ":" + port + "\"");
        managed.put("online-mode", String.valueOf(onlineMode));
        managed.put("player-info-forwarding-mode", "\"legacy\"");

        if (!Files.isRegularFile(file)) {
            List<String> lines = new ArrayList<>();
            lines.add("config-version = \"2.7\"");
            managed.forEach((key, value) -> lines.add(key + " = " + value));
            lines.add("motd = \"<aqua>KalliCloud Proxy\"");
            lines.add("show-max-players = " + maxPlayers);
            lines.add("force-key-authentication = false");
            lines.add("");
            addEmptyRouting(lines);
            Files.write(file, lines, StandardCharsets.UTF_8);
            return;
        }

        List<String> lines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
        // Velocitys Beispiel-Server (lobby/factions/minigames auf 3006x) wuerden als tote Ziele registriert bleiben.
        if (lines.stream().anyMatch(l -> l.matches("\\s*lobby\\s*=\\s*\"127\\.0\\.0\\.1:30066\".*"))) {
            removeSections(lines, "servers", "forced-hosts");
            addEmptyRouting(lines);
        }
        int firstSection = firstSection(lines);
        for (Map.Entry<String, String> entry : managed.entrySet()) {
            Pattern key = Pattern.compile("^\\s*" + Pattern.quote(entry.getKey()) + "\\s*=.*");
            boolean found = false;
            for (int i = 0; i < firstSection; i++) {
                if (key.matcher(lines.get(i)).matches()) {
                    lines.set(i, entry.getKey() + " = " + entry.getValue());
                    found = true;
                }
            }
            if (!found) {
                lines.add(0, entry.getKey() + " = " + entry.getValue());
                firstSection++;
            }
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static void addEmptyRouting(List<String> lines) {
        lines.add("[servers]");
        lines.add("try = []");
        lines.add("");
        lines.add("[forced-hosts]");
    }

    private static int firstSection(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().startsWith("[")) {
                return i;
            }
        }
        return lines.size();
    }

    private static void removeSections(List<String> lines, String... names) {
        List<String> drop = List.of(names);
        boolean dropping = false;
        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            // Ueberschrift "[name]"; mehrzeilige Listen beginnen nicht mit Buchstaben in Klammern.
            if (trimmed.matches("\\[[a-zA-Z][\\w.-]*]")) {
                dropping = drop.contains(trimmed.substring(1, trimmed.length() - 1));
            }
            if (!dropping) {
                kept.add(line);
            }
        }
        lines.clear();
        lines.addAll(kept);
    }
}

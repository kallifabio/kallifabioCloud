package de.kallifabio.cloud.master.cluster;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Was ein Standby braucht, um jederzeit uebernehmen zu koennen: Config, Gruppen, Selektoren, API-Keys und
 * Templates des fuehrenden Masters. Einstellungen, die pro Rechner verschieden sind, bleiben beim Einspielen
 * erhalten; {@code Cluster.yml} wird nie uebertragen.
 */
public final class ClusterSnapshot {

    static final List<String> FILES = List.of("config/CloudSystem_Config.yml", "config/ServerGroups.yml",
            "config/Signs.yml", "config/SignLayout.yml", "data/api-keys.json", "data/persistent-servers.json");

    /** Schluessel der Hauptconfig, die zum jeweiligen Rechner gehoeren. */
    static final List<String> NODE_LOCAL_KEYS = List.of("CloudMaster.Hostname", "CloudMaster.Port",
            "CloudMaster.Network.TcpPort", "CloudMaster.Network.UdpPort", "CloudMaster.Network.ConnectHost",
            "CloudMaster.Network.GameHost", "CloudMaster.Network.FailoverHosts", "CloudMaster.API.Port",
            "CloudWrapper");

    private final Path root;

    public ClusterSnapshot(Path root) {
        this.root = root;
    }

    private List<Path> sources() throws IOException {
        List<Path> result = new ArrayList<>();
        for (String file : FILES) {
            Path path = root.resolve(file);
            if (Files.isRegularFile(path)) {
                result.add(path);
            }
        }
        Path templates = root.resolve("templates");
        if (Files.isDirectory(templates)) {
            try (Stream<Path> walk = Files.walk(templates)) {
                walk.filter(Files::isRegularFile).sorted().forEach(result::add);
            }
        }
        return result;
    }

    /** Aendert sich nur, wenn sich Inhalt aendert (Pfad, Groesse, Aenderungszeit). */
    public String fingerprint() throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path path : sources()) {
                String line = root.relativize(path).toString().replace('\\', '/') + "|" + Files.size(path) + "|"
                        + Files.getLastModifiedTime(path).toMillis() + "\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void write(OutputStream out) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Path path : sources()) {
                zip.putNextEntry(new ZipEntry(root.relativize(path).toString().replace('\\', '/')));
                Files.copy(path, zip);
                zip.closeEntry();
            }
        }
    }

    /** Spielt ein Archiv ein. Templates, die es beim fuehrenden Master nicht mehr gibt, verschwinden auch hier. */
    public void apply(InputStream archive) throws IOException {
        Path staging = Files.createTempDirectory("cluster-sync-");
        try {
            Path normalized = staging.toAbsolutePath().normalize();
            try (ZipInputStream zip = new ZipInputStream(archive)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    Path target = normalized.resolve(name).normalize();
                    if (!target.startsWith(normalized) || !(FILES.contains(name) || name.startsWith("templates/"))) {
                        throw new IOException("Unexpected entry in cluster snapshot: " + name);
                    }
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Map<String, Object> local = nodeLocalValues();
            for (String file : FILES) {
                Path source = staging.resolve(file);
                if (Files.isRegularFile(source)) {
                    Files.createDirectories(root.resolve(file).getParent());
                    Files.copy(source, root.resolve(file), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            restore(local);
            Path templates = root.resolve("templates");
            delete(templates);
            Path staged = staging.resolve("templates");
            if (Files.isDirectory(staged)) {
                copy(staged, templates);
            }
        } finally {
            delete(staging);
        }
    }

    private Map<String, Object> nodeLocalValues() {
        Map<String, Object> values = new LinkedHashMap<>();
        Path config = root.resolve(FILES.get(0));
        if (Files.isRegularFile(config)) {
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(config.toFile());
            for (String key : NODE_LOCAL_KEYS) {
                if (yaml.isConfigurationSection(key)) {
                    for (String child : yaml.getConfigurationSection(key).getKeys(true)) {
                        if (!yaml.isConfigurationSection(key + "." + child)) {
                            values.put(key + "." + child, yaml.get(key + "." + child));
                        }
                    }
                } else if (yaml.contains(key)) {
                    values.put(key, yaml.get(key));
                }
            }
        }
        return values;
    }

    private void restore(Map<String, Object> local) throws IOException {
        Path config = root.resolve(FILES.get(0));
        if (local.isEmpty() || !Files.isRegularFile(config)) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(config.toFile());
        local.forEach(yaml::set);
        yaml.save(config.toFile());
    }

    private static void copy(Path source, Path target) throws IOException {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path path : walk.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}

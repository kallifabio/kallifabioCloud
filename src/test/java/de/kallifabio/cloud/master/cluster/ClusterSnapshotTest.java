package de.kallifabio.cloud.master.cluster;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ClusterSnapshotTest {

    @TempDir
    Path tmp;

    private Path file(Path root, String relative, String content) throws IOException {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    @Test
    void standbyGetsThePrimaryStateButKeepsItsOwnAddresses() throws IOException {
        Path primary = tmp.resolve("primary");
        Path standby = tmp.resolve("standby");
        file(primary, "config/CloudSystem_Config.yml", "CloudMaster:\n  Hostname: 10.0.0.1\n  API:\n    Port: 8081\n    AdminKey: shared\n  MOTD:\n    Line1: from-primary\nCloudWrapper:\n  RouteHost: 10.0.0.1\n");
        file(primary, "config/ServerGroups.yml", "groups: primary\n");
        file(primary, "templates/Lobby/server.properties", "motd=primary");
        file(primary, "config/Cluster.yml", "Cluster: primary-only\n");
        file(standby, "config/CloudSystem_Config.yml", "CloudMaster:\n  Hostname: 10.0.0.2\n  API:\n    Port: 8181\nCloudWrapper:\n  RouteHost: 10.0.0.2\n");
        file(standby, "config/Cluster.yml", "Cluster: standby\n");
        file(standby, "templates/Deleted/old.txt", "gone on primary");

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        new ClusterSnapshot(primary).write(archive);
        new ClusterSnapshot(standby).apply(new ByteArrayInputStream(archive.toByteArray()));

        YamlConfiguration config = YamlConfiguration.loadConfiguration(standby.resolve("config/CloudSystem_Config.yml").toFile());
        assertEquals("from-primary", config.getString("CloudMaster.MOTD.Line1"));
        assertEquals("shared", config.getString("CloudMaster.API.AdminKey"));
        assertEquals("10.0.0.2", config.getString("CloudMaster.Hostname"), "node address stays");
        assertEquals(8181, config.getInt("CloudMaster.API.Port"));
        assertEquals("10.0.0.2", config.getString("CloudWrapper.RouteHost"));
        assertEquals("motd=primary", Files.readString(standby.resolve("templates/Lobby/server.properties")));
        assertFalse(Files.exists(standby.resolve("templates/Deleted")));
        assertEquals("Cluster: standby\n", Files.readString(standby.resolve("config/Cluster.yml")), "never synced");
    }

    @Test
    void fingerprintChangesOnlyWithTheContent() throws IOException {
        Path primary = tmp.resolve("primary");
        file(primary, "config/ServerGroups.yml", "a");
        ClusterSnapshot snapshot = new ClusterSnapshot(primary);
        String first = snapshot.fingerprint();
        assertEquals(first, snapshot.fingerprint());
        file(primary, "templates/Lobby/new.txt", "b");
        assertNotEquals(first, snapshot.fingerprint());
    }

    @Test
    void foreignPathsInTheArchiveAreRejected() throws IOException {
        for (String evil : new String[]{"../evil.txt", "config/Cluster.yml", "modules/x.jar"}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry(evil));
                zip.write('x');
                zip.closeEntry();
            }
            assertThrows(IOException.class, () ->
                    new ClusterSnapshot(tmp.resolve("s")).apply(new ByteArrayInputStream(bytes.toByteArray())), evil);
        }
    }
}

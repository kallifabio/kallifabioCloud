package de.kallifabio.cloud.wrapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class VelocityConfigTest {

    @TempDir
    Path dir;

    @Test
    void detectsVelocityByJarContentEvenAfterRenaming() throws IOException {
        assertFalse(VelocityConfig.isVelocity(dir, "proxy"));
        assertTrue(VelocityConfig.isVelocity(dir, "Velocity"));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("bungeecord.jar")))) {
            zip.putNextEntry(new ZipEntry("com/velocitypowered/proxy/Velocity.class"));
            zip.closeEntry();
        }
        assertTrue(VelocityConfig.isVelocity(dir, "proxy"));
    }

    @Test
    void newFileUsesLegacyForwardingAndNoStaticServers() throws IOException {
        VelocityConfig.write(dir, "0.0.0.0", 25577, true, 500);
        String toml = Files.readString(dir.resolve("velocity.toml"));
        assertTrue(toml.contains("bind = \"0.0.0.0:25577\""));
        assertTrue(toml.contains("player-info-forwarding-mode = \"legacy\""));
        assertTrue(toml.contains("try = []"));
        assertTrue(toml.contains("[forced-hosts]"));
    }

    @Test
    void existingSettingsStayAndSampleServersAreRemoved() throws IOException {
        Files.writeString(dir.resolve("velocity.toml"), String.join("\n",
                "config-version = \"2.7\"", "bind = \"0.0.0.0:1\"", "motd = \"mine\"", "",
                "[servers]", "lobby = \"127.0.0.1:30066\"", "try = [", "\"lobby\"", "]", "",
                "[forced-hosts]", "\"lobby.example.com\" = [", "\"lobby\"", "]", "",
                "[advanced]", "compression-threshold = 256"));
        VelocityConfig.write(dir, "127.0.0.1", 25600, false, 100);
        String toml = Files.readString(dir.resolve("velocity.toml"));
        assertTrue(toml.contains("motd = \"mine\""));
        assertTrue(toml.contains("bind = \"127.0.0.1:25600\""));
        assertTrue(toml.contains("online-mode = false"));
        assertTrue(toml.contains("compression-threshold = 256"));
        assertFalse(toml.contains("30066"));
        assertFalse(toml.contains("lobby.example.com"));
        assertEquals(1, toml.split("\\[servers]", -1).length - 1);
    }
}

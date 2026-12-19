package de.kallifabio.cloud.wrapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TemplateApplierTest {

    @TempDir
    Path tmp;

    private Path file(Path root, String relative, String content) throws IOException {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    @Test
    void staticServerKeepsItsDataButGetsNewJarsAndNewFiles() throws IOException {
        Path template = tmp.resolve("template");
        Path server = tmp.resolve("server");
        file(template, "paper.jar", "new-jar");
        file(template, "plugins/Lobby.jar", "new-plugin");
        file(template, "plugins/Lobby/config.yml", "template-config");
        file(template, "world/level.dat", "template-world");
        file(template, "added.yml", "new-file");
        file(server, "paper.jar", "old-jar");
        file(server, "plugins/Lobby/config.yml", "edited-on-server");
        file(server, "world/level.dat", "players-built-this");

        TemplateApplier.updateStatic(template, server);

        assertEquals("new-jar", Files.readString(server.resolve("paper.jar")));
        assertEquals("new-plugin", Files.readString(server.resolve("plugins/Lobby.jar")));
        assertEquals("new-file", Files.readString(server.resolve("added.yml")));
        assertEquals("edited-on-server", Files.readString(server.resolve("plugins/Lobby/config.yml")));
        assertEquals("players-built-this", Files.readString(server.resolve("world/level.dat")));
    }

    @Test
    void lastLogsOfADynamicServerAreKeptAndLimited() throws IOException {
        Path server = tmp.resolve("server");
        Path archive = tmp.resolve("archive");
        for (int i = 0; i < 25; i++) {
            file(server, "logs/latest.log", "crash " + i);
            TemplateApplier.keepLog(server, archive, "Lobby-1");
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try (Stream<Path> logs = Files.list(archive.resolve("Lobby-1"))) {
            assertEquals(20, logs.count());
        }
        TemplateApplier.keepLog(tmp.resolve("empty"), archive, "Lobby-9"); // kein Log: nichts zu tun
        assertFalse(Files.exists(archive.resolve("Lobby-9")));
    }
}

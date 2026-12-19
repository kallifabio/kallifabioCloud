package de.kallifabio.cloud.wrapper;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DockerRuntimeTest {

    @Test
    void wrapsTheJavaCommandAndPublishesOnlyOnTheBindAddress() {
        List<String> command = DockerRuntime.command("docker", DockerRuntime.containerName("Wrapper-ab12", "Lobby-1"),
                Path.of("servers", "Lobby", "Lobby-1"), 1024, "127.0.0.1", 25565, Map.of("CLOUD_SERVER_NAME", "Lobby-1"),
                "", DockerRuntime.DEFAULT_IMAGE, List.of("java", "-Xmx1024M", "-jar", "spigot.jar", "--nogui"));
        String line = String.join(" ", command);
        assertTrue(line.startsWith("docker run --rm -i --init --name kallicloud-ab12-Lobby-1"));
        assertTrue(line.contains("-p 127.0.0.1:25565:25565"));
        assertTrue(line.contains("--memory 1536m"));
        assertTrue(line.contains("-e CLOUD_SERVER_NAME=Lobby-1"));
        assertFalse(command.contains("--user"));
        assertTrue(line.endsWith("eclipse-temurin:21-jre java -Xmx1024M -jar spigot.jar --nogui"));
    }

    @Test
    void parsesDockerStats() {
        assertEquals(new DockerRuntime.Stats(12.5, 512), DockerRuntime.parseStats("12.50%;512MiB / 1.25GiB"));
        assertEquals(1536, DockerRuntime.parseStats("0.00%;1.5GiB / 2GiB").memoryMb());
        assertNull(DockerRuntime.parseStats("Error: No such container"));
    }
}

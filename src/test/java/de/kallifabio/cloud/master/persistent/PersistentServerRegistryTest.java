package de.kallifabio.cloud.master.persistent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PersistentServerRegistryTest {

    @TempDir
    Path tmp;

    @Test
    void assignmentsSurviveARestartAndCanBeReleased() {
        Path file = tmp.resolve("data/persistent-servers.json");
        PersistentServerRegistry first = new PersistentServerRegistry(file);
        first.assign("Survival-1", "Survival", "Wrapper-a", 25570);

        PersistentServerRegistry restarted = new PersistentServerRegistry(file);
        PersistentServerRegistry.Pin pin = restarted.pin("survival-1").orElseThrow();
        assertEquals("Wrapper-a", pin.wrapperId());
        assertEquals(25570, pin.port());

        assertTrue(restarted.release("Survival-1"));
        assertFalse(restarted.release("Survival-1"));
        assertTrue(new PersistentServerRegistry(file).all().isEmpty());
    }

    @Test
    void brokenFileDoesNotStopTheMaster() throws IOException {
        Path file = tmp.resolve("broken.json");
        Files.writeString(file, "{not json");
        assertTrue(new PersistentServerRegistry(file).all().isEmpty());
    }
}

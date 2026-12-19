package de.kallifabio.cloud.wrapper;

import de.kallifabio.cloud.libs.logging.CentralLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Bleibende ID eines Wrappers: daran haengen persistente Server und {@code ServerGroup.X.Nodes}. */
final class WrapperIdentity {

    private WrapperIdentity() {
    }

    static String resolve(String configured, Path file) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        try {
            if (Files.isRegularFile(file)) {
                String stored = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!stored.isEmpty()) {
                    return stored;
                }
            }
        } catch (IOException e) {
            CentralLogger.warn("Wrapper", "Wrapper-ID nicht lesbar: " + e.getMessage());
        }
        String generated = "Wrapper-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            Path absolute = file.toAbsolutePath();
            Files.createDirectories(absolute.getParent());
            Files.writeString(absolute, generated, StandardCharsets.UTF_8);
        } catch (IOException e) {
            CentralLogger.warn("Wrapper", "Wrapper-ID nicht speicherbar, aendert sich beim naechsten Start: " + e.getMessage());
        }
        return generated;
    }
}

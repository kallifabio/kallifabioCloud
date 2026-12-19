package de.kallifabio.cloud.master.persistent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.kallifabio.cloud.libs.logging.CentralLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Feste Identitaet persistenter Server: Name, Wrapper (dort liegt die Welt) und Port bleiben ueber Neustarts der
 * Cloud gleich. Ein solcher Server startet nie auf einem anderen Wrapper - lieber wartet er, als mit leerer Welt
 * neu zu beginnen.
 */
public final class PersistentServerRegistry {

    public record Pin(String group, String wrapperId, int port, long since) {
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path file;
    private final Map<String, Pin> pins = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    public PersistentServerRegistry(Path file) {
        this.file = file;
        reload();
    }

    public synchronized void reload() {
        pins.clear();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonObject loaded = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : loaded.entrySet()) {
                JsonObject pin = entry.getValue().getAsJsonObject();
                pins.put(entry.getKey(), new Pin(pin.get("group").getAsString(), pin.get("wrapperId").getAsString(),
                        pin.get("port").getAsInt(), pin.get("since").getAsLong()));
            }
        } catch (IOException | RuntimeException e) {
            CentralLogger.warn("Persistent", "Zuordnungen nicht lesbar (" + file + "): " + e.getMessage());
        }
    }

    public synchronized Optional<Pin> pin(String serverName) {
        return Optional.ofNullable(pins.get(serverName));
    }

    public synchronized Map<String, Pin> all() {
        return new TreeMap<>(pins);
    }

    public synchronized void assign(String serverName, String group, String wrapperId, int port) {
        Pin previous = pins.get(serverName);
        Pin next = new Pin(group, wrapperId, port,
                previous != null && previous.wrapperId().equals(wrapperId) ? previous.since() : System.currentTimeMillis());
        if (!next.equals(previous)) {
            pins.put(serverName, next);
            save();
        }
    }

    /** Loest nur die Zuordnung - Dateien und Welt bleiben auf dem alten Wrapper liegen. */
    public synchronized boolean release(String serverName) {
        if (pins.remove(serverName) == null) {
            return false;
        }
        save();
        return true;
    }

    private void save() {
        try {
            Path absolute = file.toAbsolutePath();
            Files.createDirectories(absolute.getParent());
            Path temp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
            JsonObject json = new JsonObject();
            pins.forEach((name, pin) -> {
                JsonObject entry = new JsonObject();
                entry.addProperty("group", pin.group());
                entry.addProperty("wrapperId", pin.wrapperId());
                entry.addProperty("port", pin.port());
                entry.addProperty("since", pin.since());
                json.add(name, entry);
            });
            Files.writeString(temp, GSON.toJson(json), StandardCharsets.UTF_8);
            try {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            CentralLogger.warn("Persistent", "Zuordnungen nicht speicherbar: " + e.getMessage());
        }
    }
}

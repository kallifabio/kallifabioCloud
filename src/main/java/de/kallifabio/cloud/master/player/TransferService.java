package de.kallifabio.cloud.master.player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Auftraege "Spieler X soll auf Server Y". Nur ein Proxy kann Spieler verschieben; jeder Proxy holt sich die
 * Auftraege fuer genau die Spieler ab, die gerade auf ihm online sind (funktioniert damit auch mit mehreren
 * Proxys). Ein neuer Auftrag ersetzt den alten; nach {@value #TTL_MS} ms verfaellt er, damit ein Spieler nicht
 * viel spaeter ueberraschend verschoben wird.
 */
public final class TransferService {

    static final long TTL_MS = 30_000L;

    public record Transfer(String playerUuid, String targetServer, String reason, long createdAt) {
    }

    private final Map<String, Transfer> pending = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public TransferService() {
        this(System::currentTimeMillis);
    }

    TransferService(LongSupplier clock) {
        this.clock = clock;
    }

    public void request(String playerUuid, String targetServer, String reason) {
        if (playerUuid == null || playerUuid.isBlank() || targetServer == null || targetServer.isBlank()) {
            return;
        }
        pending.put(key(playerUuid), new Transfer(playerUuid, targetServer, reason == null ? "" : reason, clock.getAsLong()));
    }

    /** Holt (und entfernt) die offenen Auftraege fuer diese Spieler. */
    public List<Transfer> claim(Collection<String> onlinePlayers) {
        long now = clock.getAsLong();
        pending.values().removeIf(t -> now - t.createdAt() > TTL_MS);
        List<Transfer> result = new ArrayList<>();
        if (onlinePlayers == null) {
            return result;
        }
        for (String uuid : onlinePlayers) {
            Transfer transfer = uuid == null ? null : pending.remove(key(uuid));
            if (transfer != null) {
                result.add(transfer);
            }
        }
        return result;
    }

    public int pendingCount() {
        return pending.size();
    }

    private static String key(String uuid) {
        return uuid.trim().toLowerCase(Locale.ROOT);
    }
}

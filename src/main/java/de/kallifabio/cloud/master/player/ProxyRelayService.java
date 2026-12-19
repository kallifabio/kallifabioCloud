package de.kallifabio.cloud.master.player;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Verbindet mehrere Proxys: merkt sich, wer im Netzwerk online ist, und reicht Nachrichten an den Proxy weiter, auf
 * dem der Empfaenger gerade ist. Jeder Proxy meldet seine Spieler beim Abholen der Auftraege; wer sich
 * {@value #PRESENCE_TTL_MS} ms nicht mehr gemeldet hat, gilt als offline.
 */
public final class ProxyRelayService {

    static final long PRESENCE_TTL_MS = 12_000L;
    static final long MESSAGE_TTL_MS = 15_000L;
    static final int MAX_QUEUED_PER_PLAYER = 50;

    public record OnlinePlayer(String uuid, String name, String server, long seenAt) {
    }

    public record Message(String targetUuid, String kind, String text, String fromUuid, String fromName,
                          Map<String, String> data, long createdAt) {
    }

    private final Map<String, OnlinePlayer> players = new ConcurrentHashMap<>();
    private final Map<String, Deque<Message>> queues = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public ProxyRelayService() {
        this(System::currentTimeMillis);
    }

    ProxyRelayService(LongSupplier clock) {
        this.clock = clock;
    }

    public void seen(String uuid, String name, String server) {
        if (uuid == null || uuid.isBlank() || name == null || name.isBlank()) {
            return;
        }
        players.put(key(uuid), new OnlinePlayer(uuid, name, server == null ? "" : server, clock.getAsLong()));
    }

    private boolean fresh(OnlinePlayer player) {
        return clock.getAsLong() - player.seenAt() <= PRESENCE_TTL_MS;
    }

    public boolean isOnline(String uuid) {
        OnlinePlayer player = uuid == null ? null : players.get(key(uuid));
        return player != null && fresh(player);
    }

    public Optional<OnlinePlayer> byName(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return players.values().stream().filter(this::fresh).filter(p -> p.name().equalsIgnoreCase(name.trim())).findFirst();
    }

    public List<OnlinePlayer> online() {
        players.values().removeIf(p -> !fresh(p));
        return players.values().stream().sorted(Comparator.comparing(p -> p.name().toLowerCase(Locale.ROOT))).toList();
    }

    /** @return die Empfaenger, die gerade online sind und die Nachricht bekommen werden */
    public List<String> send(Collection<String> targets, String kind, String text, String fromUuid, String fromName,
                             Map<String, String> data) {
        List<String> delivered = new ArrayList<>();
        long now = clock.getAsLong();
        for (String target : targets) {
            if (!isOnline(target)) {
                continue;
            }
            Deque<Message> queue = queues.computeIfAbsent(key(target), k -> new ArrayDeque<>());
            synchronized (queue) {
                if (queue.size() >= MAX_QUEUED_PER_PLAYER) {
                    queue.removeFirst();
                }
                queue.addLast(new Message(target, kind, text, fromUuid, fromName, data, now));
            }
            delivered.add(target);
        }
        return delivered;
    }

    /** Holt (und entfernt) die Nachrichten fuer die Spieler eines Proxys. */
    public List<Message> claim(Collection<String> uuids) {
        long now = clock.getAsLong();
        List<Message> result = new ArrayList<>();
        for (String uuid : uuids) {
            Deque<Message> queue = uuid == null ? null : queues.remove(key(uuid));
            if (queue == null) {
                continue;
            }
            synchronized (queue) {
                queue.stream().filter(m -> now - m.createdAt() <= MESSAGE_TTL_MS).forEach(result::add);
            }
        }
        return result;
    }

    private static String key(String uuid) {
        return uuid.trim().toLowerCase(Locale.ROOT);
    }
}

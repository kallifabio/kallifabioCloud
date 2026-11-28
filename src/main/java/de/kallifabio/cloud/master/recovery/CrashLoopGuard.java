package de.kallifabio.cloud.master.recovery;

import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.events.EventTimelineService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Erkennt Crash-Loops pro Gruppe.
 *
 * Die serverbezogene Quarantaene reicht nicht, weil Ersatzserver immer einen neuen Namen
 * bekommen (group-replacement-timestamp). Hier zaehlen deshalb alle Abstuerze einer Gruppe in
 * einem Zeitfenster. Wird die Schwelle erreicht, wird die Gruppe pausiert: es werden keine
 * Server dieser Gruppe mehr automatisch (oder manuell) gestartet, bis sie wieder freigegeben wird.
 */
public final class CrashLoopGuard {

    private final ConfigManager config;
    private final EventTimelineService events;
    private final Map<String, Deque<Long>> crashesByGroup = new ConcurrentHashMap<>();
    private final Map<String, PausedGroup> pausedGroups = new ConcurrentHashMap<>();
    private final Map<String, Long> crashTotals = new ConcurrentHashMap<>();

    /** Gesamtzahl der Abstuerze pro Gruppe seit Master-Start (fuer Prometheus). */
    public Map<String, Long> totalsByGroup() {
        return new java.util.TreeMap<>(crashTotals);
    }

    /** Weg nach aussen: Dashboard-Alert + Webhook. In Tests leer. */
    public interface Notifier {
        void critical(String component, String id, String message);
    }

    private final Notifier notifier;
    private static final long REMINDER_INTERVAL_MS = 10 * 60_000L;

    public CrashLoopGuard(ConfigManager config, EventTimelineService events) {
        this(config, events, (component, id, message) -> {
        });
    }

    public CrashLoopGuard(ConfigManager config, EventTimelineService events, Notifier notifier) {
        this.config = config;
        this.events = events;
        this.notifier = notifier;
    }

    /** Erinnert alle 10 Minuten an noch pausierte Gruppen (Dashboard-Alerts laufen nach 5 Minuten ab). */
    public void remindPausedGroups() {
        long now = System.currentTimeMillis();
        for (PausedGroup paused : pausedGroups.values()) {
            if (now - paused.lastReminderAt.get() >= REMINDER_INTERVAL_MS) {
                paused.lastReminderAt.set(now);
                notifier.critical("group", paused.group, "Group " + paused.group + " is still paused by the crash-loop guard"
                        + " (resume with: crashloop resume " + paused.group + ")");
            }
        }
    }

    /** Registriert einen Absturz. Gibt true zurueck, wenn die Gruppe dadurch pausiert wurde. */
    public boolean recordCrash(String groupName, String serverName) {
        if (groupName == null || groupName.isBlank()) {
            return false;
        }
        crashTotals.merge(groupName, 1L, Long::sum);
        if (!isEnabled()) {
            return false;
        }
        String key = key(groupName);
        long now = System.currentTimeMillis();
        long windowMs = windowSeconds() * 1000L;
        int crashesInWindow;
        Deque<Long> deque = crashesByGroup.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast(now);
            while (!deque.isEmpty() && now - deque.peekFirst() > windowMs) {
                deque.pollFirst();
            }
            crashesInWindow = deque.size();
        }
        if (crashesInWindow < threshold() || pausedGroups.containsKey(key)) {
            return false;
        }
        long autoResumeMs = autoResumeMinutes() * 60_000L;
        pausedGroups.put(key, new PausedGroup(groupName, now, autoResumeMs > 0 ? now + autoResumeMs : 0L,
                crashesInWindow, serverName));
        CentralLogger.warn("CrashLoop", "Gruppe " + groupName + " pausiert: " + crashesInWindow
                + " Abstuerze in " + windowSeconds() + "s (letzter: " + serverName + ")");
        events.publish("GROUP_CRASH_LOOP_PAUSED", "group:" + groupName, "CRITICAL",
                "Group paused after " + crashesInWindow + " crashes in " + windowSeconds() + "s",
                Map.of("group", groupName, "crashes", crashesInWindow, "windowSeconds", windowSeconds(),
                        "lastServer", serverName == null ? "" : serverName));
        notifier.critical("group", groupName, "Group " + groupName + " paused: " + crashesInWindow + " crashes in "
                + windowSeconds() + "s (last: " + serverName + "). No more servers are started until: crashloop resume " + groupName);
        return true;
    }

    /** True, wenn fuer diese Gruppe keine Server gestartet werden duerfen. Hebt abgelaufene Pausen auf. */
    public boolean isPaused(String groupName) {
        if (groupName == null || !isEnabled()) {
            return false;
        }
        String key = key(groupName);
        PausedGroup paused = pausedGroups.get(key);
        if (paused == null) {
            return false;
        }
        if (paused.autoResumeAt > 0 && System.currentTimeMillis() >= paused.autoResumeAt) {
            resume(groupName, "auto-resume timer elapsed");
            return false;
        }
        return true;
    }

    public boolean resume(String groupName, String reason) {
        if (groupName == null) {
            return false;
        }
        String key = key(groupName);
        PausedGroup removed = pausedGroups.remove(key);
        crashesByGroup.remove(key);
        if (removed == null) {
            return false;
        }
        CentralLogger.info("CrashLoop", "Gruppe " + removed.group + " freigegeben: " + reason);
        events.publish("GROUP_CRASH_LOOP_RESUMED", "group:" + removed.group, "INFO",
                "Group resumed: " + reason, Map.of("group", removed.group));
        return true;
    }

    public List<Map<String, Object>> pausedSnapshot() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (PausedGroup paused : pausedGroups.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("group", paused.group);
            item.put("pausedAt", paused.pausedAt);
            item.put("autoResumeAt", paused.autoResumeAt);
            item.put("crashes", paused.crashes);
            item.put("lastServer", paused.lastServer);
            result.add(item);
        }
        return result;
    }

    public Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("enabled", isEnabled());
        state.put("threshold", threshold());
        state.put("windowSeconds", windowSeconds());
        state.put("autoResumeMinutes", autoResumeMinutes());
        state.put("pausedGroups", pausedSnapshot());
        Map<String, Integer> recent = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        long windowMs = windowSeconds() * 1000L;
        crashesByGroup.forEach((group, deque) -> {
            synchronized (deque) {
                long count = deque.stream().filter(ts -> now - ts <= windowMs).count();
                if (count > 0) {
                    recent.put(group, (int) count);
                }
            }
        });
        state.put("recentCrashesByGroup", recent);
        return state;
    }

    private boolean isEnabled() {
        return config == null || config.isCrashLoopEnabled();
    }

    private int threshold() {
        return config == null ? 4 : config.getCrashLoopThreshold();
    }

    private int windowSeconds() {
        return config == null ? 300 : config.getCrashLoopWindowSeconds();
    }

    private int autoResumeMinutes() {
        return config == null ? 0 : config.getCrashLoopAutoResumeMinutes();
    }

    private static String key(String group) {
        return group.toLowerCase(Locale.ROOT);
    }

    private static final class PausedGroup {
        final String group;
        final long pausedAt;
        final long autoResumeAt;
        final int crashes;
        final String lastServer;
        final java.util.concurrent.atomic.AtomicLong lastReminderAt;

        PausedGroup(String group, long pausedAt, long autoResumeAt, int crashes, String lastServer) {
            this.group = group;
            this.pausedAt = pausedAt;
            this.autoResumeAt = autoResumeAt;
            this.crashes = crashes;
            this.lastServer = lastServer;
            this.lastReminderAt = new java.util.concurrent.atomic.AtomicLong(pausedAt);
        }
    }
}

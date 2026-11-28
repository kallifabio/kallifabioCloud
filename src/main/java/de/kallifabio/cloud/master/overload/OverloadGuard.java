package de.kallifabio.cloud.master.overload;

import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.master.ServerInstance;
import de.kallifabio.cloud.master.WrapperConnection;
import de.kallifabio.cloud.master.events.EventTimelineService;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Ueberlastschutz beim Starten neuer Server.
 *
 * Ein Wrapper nimmt nur dann einen neuen Server an, wenn
 * <ul>
 *   <li>seine System-CPU unter {@code MaxCpuPercent} liegt,</li>
 *   <li>nach dem Start noch {@code ReserveRamMb} frei bleiben und</li>
 *   <li>nicht schon {@code MaxConcurrentStarts} Server gleichzeitig hochfahren (Starts auf einem Host
 *       konkurrieren um CPU und Disk und verlaengern sich gegenseitig).</li>
 * </ul>
 * Passt gerade kein Wrapper, wird der Start nicht verworfen, sondern zurueckgestellt und spaeter erneut versucht.
 */
public final class OverloadGuard {

    /** Die Werte, die der Guard braucht. In Produktion kommen sie aus der Config, in Tests aus einem Stub. */
    public interface Settings {
        boolean enabled();

        double maxCpuPercent();

        int reserveRamMb();

        int maxConcurrentStarts();

        int deferTimeoutSeconds();
    }

    private final Settings settings;
    private final EventTimelineService events;
    private final ConcurrentLinkedQueue<PendingStart> pending = new ConcurrentLinkedQueue<>();

    public OverloadGuard(ConfigManager config, EventTimelineService events) {
        this(new Settings() {
            public boolean enabled() { return config == null || config.isOverloadProtectionEnabled(); }
            public double maxCpuPercent() { return config == null ? 85.0 : config.getOverloadMaxCpuPercent(); }
            public int reserveRamMb() { return config == null ? 0 : config.getOverloadReserveRamMb(); }
            public int maxConcurrentStarts() { return config == null ? 2 : config.getOverloadMaxConcurrentStarts(); }
            public int deferTimeoutSeconds() { return config == null ? 300 : config.getOverloadDeferTimeoutSeconds(); }
        }, events);
    }

    public OverloadGuard(Settings settings, EventTimelineService events) {
        this.settings = settings;
        this.events = events;
    }

    public boolean isEnabled() {
        return settings.enabled();
    }

    /** Reicht Platz/CPU auf diesem Wrapper fuer einen weiteren Server? */
    public boolean canAccept(WrapperConnection wrapper, int effectiveAvailableMb, int requiredMb,
                             Collection<ServerInstance> allServers) {
        if (wrapper == null || !wrapper.isHealthy()) {
            return false;
        }
        if (isRejectedRecently(wrapper.getWrapperId())) {
            return false;
        }
        if (!isEnabled()) {
            return effectiveAvailableMb >= requiredMb && wrapper.getCpuUsage() < 98.0;
        }
        if (effectiveAvailableMb < requiredMb + reserveFor(wrapper)) {
            return false;
        }
        if (wrapper.getCpuUsage() >= settings.maxCpuPercent()) {
            return false;
        }
        return startingOn(wrapper.getWrapperId(), allServers) < settings.maxConcurrentStarts();
    }

    /**
     * Freizuhaltender RAM. Auf sehr kleinen Wrappern hoechstens 1/8 des Speichers, damit ein Dev-Rechner mit
     * wenig RAM nicht komplett blockiert wird.
     */
    public int reserveFor(WrapperConnection wrapper) {
        int configured = settings.reserveRamMb();
        return Math.min(configured, Math.max(0, wrapper.getMaxMemory() / 8));
    }

    private final java.util.Map<String, Long> rejectedUntil = new java.util.concurrent.ConcurrentHashMap<>();

    /** Der Wrapper hat einen Start wegen zu wenig echtem RAM abgelehnt: eine Weile keine neuen Server dorthin. */
    public void markWrapperRejected(String wrapperId, long forMs) {
        rejectedUntil.put(wrapperId, System.currentTimeMillis() + forMs);
    }

    private boolean isRejectedRecently(String wrapperId) {
        Long until = rejectedUntil.get(wrapperId);
        if (until == null) {
            return false;
        }
        if (until < System.currentTimeMillis()) {
            rejectedUntil.remove(wrapperId);
            return false;
        }
        return true;
    }

    public int startingOn(String wrapperId, Collection<ServerInstance> allServers) {
        int count = 0;
        for (ServerInstance server : allServers) {
            if (wrapperId.equals(server.wrapperId) && isStarting(server.status)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isStarting(String status) {
        return "STARTING".equalsIgnoreCase(status)
                || "PREPARING".equalsIgnoreCase(status)
                || "QUEUED".equalsIgnoreCase(status);
    }

    /** Stellt einen Start zurueck. Gibt false zurueck, wenn er schon wartet. */
    public boolean defer(String serverName, String groupName) {
        for (PendingStart existing : pending) {
            if (existing.serverName.equalsIgnoreCase(serverName)) {
                return false;
            }
        }
        pending.add(new PendingStart(serverName, groupName, System.currentTimeMillis()));
        events.publish("SERVER_START_DEFERRED", "server:" + serverName, "WARNING",
                "Start deferred: all wrappers are busy (CPU/RAM/concurrent starts)",
                Map.of("server", serverName, "group", groupName, "pending", pending.size()));
        return true;
    }

    /**
     * Alle wartenden Starts (aelteste zuerst). Abgelaufene werden verworfen und gemeldet. Die Eintraege bleiben in der
     * Warteschlange, bis {@link #remove} sie entfernt - so behaelt ein erneut zurueckgestellter Start seine urspruengliche
     * Wartezeit (sonst liefe das Timeout nie ab) und erzeugt kein neues Event pro Versuch.
     */
    public List<PendingStart> due() {
        long timeoutMs = settings.deferTimeoutSeconds() * 1000L;
        long now = System.currentTimeMillis();
        List<PendingStart> due = new ArrayList<>();
        Iterator<PendingStart> iterator = pending.iterator();
        while (iterator.hasNext()) {
            PendingStart start = iterator.next();
            if (now - start.enqueuedAt > timeoutMs) {
                iterator.remove();
                events.publish("SERVER_START_EXPIRED", "server:" + start.serverName, "CRITICAL",
                        "Deferred start dropped after " + (timeoutMs / 1000) + "s without free capacity",
                        Map.of("server", start.serverName, "group", start.groupName));
                continue;
            }
            due.add(start);
        }
        return due;
    }

    public boolean remove(String serverName) {
        return pending.removeIf(p -> p.serverName.equalsIgnoreCase(serverName));
    }

    public int pendingCount() {
        return pending.size();
    }

    public Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("enabled", isEnabled());
        state.put("maxCpuPercent", settings.maxCpuPercent());
        state.put("reserveRamMb", settings.reserveRamMb());
        state.put("maxConcurrentStartsPerWrapper", settings.maxConcurrentStarts());
        state.put("deferTimeoutSeconds", settings.deferTimeoutSeconds());
        List<Map<String, Object>> queue = new ArrayList<>();
        for (PendingStart start : pending) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("server", start.serverName);
            item.put("group", start.groupName);
            item.put("waitingMs", System.currentTimeMillis() - start.enqueuedAt);
            queue.add(item);
        }
        state.put("deferredStarts", queue);
        return state;
    }

    public record PendingStart(String serverName, String groupName, long enqueuedAt) {
    }
}

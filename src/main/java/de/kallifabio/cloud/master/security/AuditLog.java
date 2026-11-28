package de.kallifabio.cloud.master.security;

import com.google.gson.Gson;
import de.kallifabio.cloud.libs.logging.CentralLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Strukturiertes Audit-Log der API: wer (Key-Name + Rolle + IP) hat wann was aufgerufen und mit welchem Ergebnis.
 * Die letzten Eintraege liegen im Speicher, alles wird zusaetzlich als JSON-Lines pro Tag nach
 * {@code logs/audit/audit-YYYY-MM-DD.jsonl} geschrieben. Es wird nie ein Key oder Request-Body protokolliert.
 */
public final class AuditLog {

    private static final int MAX_IN_MEMORY = 2_000;

    private final Path directory;
    private final Gson gson = new Gson();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();

    private final java.util.function.IntSupplier retentionDays;
    private volatile java.time.LocalDate lastPurgeDay;

    public AuditLog(Path directory) {
        this(directory, () -> 30);
    }

    /** @param retentionDays wie viele Tage Dateien behalten werden (0 = nie loeschen) */
    public AuditLog(Path directory, java.util.function.IntSupplier retentionDays) {
        this.directory = directory;
        this.retentionDays = retentionDays;
    }

    /** Loescht Tagesdateien, die aelter als die Aufbewahrungszeit sind. Gibt die Anzahl geloeschter Dateien zurueck. */
    public int purgeExpired() {
        int days = retentionDays.getAsInt();
        if (days <= 0 || !Files.isDirectory(directory)) {
            return 0;
        }
        LocalDate oldestToKeep = LocalDate.now().minusDays(days);
        int removed = 0;
        try (java.util.stream.Stream<Path> files = Files.list(directory)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith("audit-") || !name.endsWith(".jsonl") || name.length() != "audit-YYYY-MM-DD.jsonl".length()) {
                    continue;
                }
                try {
                    LocalDate day = LocalDate.parse(name.substring(6, 16));
                    if (day.isBefore(oldestToKeep)) {
                        Files.deleteIfExists(file);
                        removed++;
                    }
                } catch (java.time.format.DateTimeParseException ignored) {
                    // fremde Datei: nicht anfassen
                }
            }
        } catch (IOException e) {
            CentralLogger.warn("AuditLog", "Aufraeumen fehlgeschlagen: " + e.getMessage());
        }
        return removed;
    }

    public void record(String requestId, String actor, String role, String ip, String method, String path,
                       int status, long durationMs, String note) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", System.currentTimeMillis());
        entry.put("requestId", requestId);
        entry.put("actor", actor == null ? "anonymous" : actor);
        entry.put("role", role == null ? "-" : role);
        entry.put("ip", ip);
        entry.put("method", method);
        entry.put("path", path);
        entry.put("status", status);
        entry.put("durationMs", durationMs);
        if (note != null && !note.isBlank()) {
            entry.put("note", note);
        }
        synchronized (recent) {
            recent.addLast(entry);
            while (recent.size() > MAX_IN_MEMORY) {
                recent.pollFirst();
            }
        }
        append(entry);
    }

    public List<Map<String, Object>> query(int limit, String actor, String method, int minStatus, String pathContains) {
        List<Map<String, Object>> snapshot;
        synchronized (recent) {
            snapshot = new ArrayList<>(recent);
        }
        Collections.reverse(snapshot);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> entry : snapshot) {
            if (result.size() >= Math.max(1, limit)) {
                break;
            }
            if (actor != null && !actor.isBlank() && !actor.equalsIgnoreCase(String.valueOf(entry.get("actor")))) {
                continue;
            }
            if (method != null && !method.isBlank() && !method.equalsIgnoreCase(String.valueOf(entry.get("method")))) {
                continue;
            }
            if (((Number) entry.get("status")).intValue() < minStatus) {
                continue;
            }
            if (pathContains != null && !pathContains.isBlank()
                    && !String.valueOf(entry.get("path")).toLowerCase(Locale.ROOT).contains(pathContains.toLowerCase(Locale.ROOT))) {
                continue;
            }
            result.add(entry);
        }
        return result;
    }

    private void append(Map<String, Object> entry) {
        try {
            LocalDate today = LocalDate.now();
            if (!today.equals(lastPurgeDay)) {
                lastPurgeDay = today;
                purgeExpired();
            }
            Files.createDirectories(directory);
            Path file = directory.resolve("audit-" + LocalDate.now() + ".jsonl");
            Files.writeString(file, gson.toJson(entry) + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            CentralLogger.warn("AuditLog", "Audit-Eintrag konnte nicht geschrieben werden: " + e.getMessage());
        }
    }
}

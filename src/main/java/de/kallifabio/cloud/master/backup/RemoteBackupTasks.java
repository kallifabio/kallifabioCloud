package de.kallifabio.cloud.master.backup;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Laufende und abgeschlossene Backup-/Restore-Auftraege an Wrapper auf anderen Rechnern. Die Arbeit passiert
 * asynchron auf dem Wrapper, der API-Aufruf liefert eine Task-ID, die ueber {@code GET /api/v1/backups/tasks}
 * abgefragt wird.
 */
public final class RemoteBackupTasks {

    public static final class Task {
        public final String id = UUID.randomUUID().toString().substring(0, 8);
        public final String type;
        public final String wrapperId;
        public final String group;
        public final String server;
        public final long createdAt = System.currentTimeMillis();
        public volatile String status = "RUNNING"; // RUNNING | DONE | FAILED
        public volatile String message = "";
        public volatile String backupName;
        public volatile long finishedAt;

        Task(String type, String wrapperId, String group, String server, String backupName) {
            this.backupName = backupName == null ? "" : backupName;
            this.type = type;
            this.wrapperId = wrapperId;
            this.group = group;
            this.server = server;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", id);
            map.put("type", type);
            map.put("wrapper", wrapperId);
            map.put("group", group);
            map.put("server", server);
            map.put("status", status);
            map.put("message", message);
            map.put("backupName", backupName);
            map.put("createdAt", createdAt);
            map.put("finishedAt", finishedAt);
            return map;
        }
    }

    private static final long TIMEOUT_MS = 30 * 60_000L;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();

    public Task start(String type, String wrapperId, String group, String server, String backupName) {
        prune();
        Task task = new Task(type, wrapperId, group, server, backupName);
        tasks.put(task.id, task);
        return task;
    }

    public void complete(String taskId, boolean success, String message, String backupName) {
        Task task = tasks.get(taskId);
        if (task == null || !"RUNNING".equals(task.status)) {
            return;
        }
        task.message = message == null ? "" : message;
        if (backupName != null && !backupName.isBlank()) {
            task.backupName = backupName;
        }
        task.finishedAt = System.currentTimeMillis();
        task.status = success ? "DONE" : "FAILED";
    }

    public Task find(String taskId) {
        return taskId == null ? null : tasks.get(taskId);
    }

    public boolean isRunning(String taskId) {
        Task task = find(taskId);
        return task != null && "RUNNING".equals(task.status);
    }

    public List<Map<String, Object>> list() {
        prune();
        List<Map<String, Object>> result = new ArrayList<>();
        tasks.values().stream().sorted((a, b) -> Long.compare(b.createdAt, a.createdAt)).forEach(t -> result.add(t.toMap()));
        return result;
    }

    /** Auftraege ohne Antwort nach 30 Minuten als fehlgeschlagen markieren, alte erledigte nach 2 Stunden vergessen. */
    private void prune() {
        long now = System.currentTimeMillis();
        for (Task task : tasks.values()) {
            if ("RUNNING".equals(task.status) && now - task.createdAt > TIMEOUT_MS) {
                complete(task.id, false, "No answer from wrapper (timeout)", null);
            }
        }
        tasks.values().removeIf(t -> !"RUNNING".equals(t.status) && now - t.finishedAt > 2 * 3_600_000L);
    }
}

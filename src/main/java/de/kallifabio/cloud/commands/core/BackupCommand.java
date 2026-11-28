package de.kallifabio.cloud.commands.core;

import de.kallifabio.cloud.commands.BaseCloudCommand;

import java.util.Map;

public class BackupCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var backups = master().getBackupManager();
        String sub = args.length == 0 ? "list" : args[0].toLowerCase();
        try {
            switch (sub) {
                case "list" -> {
                    for (Map<String, Object> b : backups.listBackups(30)) {
                        info(b.get("name") + "  scope=" + b.get("scope") + "  " + b.get("size") + " bytes"
                                + (Boolean.TRUE.equals(b.get("restorable")) ? "" : "  (nur Staging-Restore)"));
                    }
                }
                case "create" -> {
                    // backup create full | templates [gruppe] | worlds <gruppe> <server>
                    String scope = args.length > 1 ? args[1] : "full";
                    String group = args.length > 2 ? args[2] : null;
                    String server = args.length > 3 ? args[3] : null;
                    if ("worlds".equalsIgnoreCase(scope)) {
                        Map<String, Object> worlds = master().backupWorlds(group, server, args.length > 4 ? args[4] : null, "console");
                        info("remote".equals(worlds.get("mode"))
                                ? "Auftrag an Wrapper gesendet: " + worlds.get("task") + " (Status: backup tasks)"
                                : "Backup erstellt: " + ((Map<?, ?>) worlds.get("backup")).get("name"));
                        break;
                    }
                    info("Backup erstellt: " + backups.createBackup(scope, group, server, "console", false).get("name"));
                    backups.pruneBackups(master().getConfigManager().getBackupKeepLast());
                }
                case "restore" -> {
                    if (args.length < 2) {
                        warn("Nutzung: " + getUsage());
                        return false;
                    }
                    Map<String, Object> result = master().restoreBackup(args[1], args.length > 2 ? args[2] : null);
                    info("remote".equals(result.get("mode"))
                            ? "Restore-Auftrag an Wrapper gesendet: " + result.get("task") + " (Status: backup tasks)"
                            : "Wiederhergestellt: " + result.get("restored") + "  Sicherheitskopie: " + result.get("safetyCopy"));
                }
                case "tasks" -> {
                    for (Map<String, Object> task : master().getRemoteBackupTasks().list()) {
                        info(task.get("id") + "  " + task.get("type") + "  " + task.get("group") + "/" + task.get("server")
                                + "  [" + task.get("status") + "]  " + task.get("message"));
                    }
                }
                case "delete" -> {
                    if (args.length < 2) {
                        warn("Nutzung: " + getUsage());
                        return false;
                    }
                    info(backups.deleteBackup(args[1]) ? "Backup geloescht." : "Backup nicht gefunden.");
                }
                default -> {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            error(e.getMessage());
            return false;
        }
        return true;
    }

    @Override
    public String getDescription() {
        return "Backups von Cloud-Daten, Templates und Welten erstellen und wiederherstellen.";
    }

    @Override
    public String getUsage() {
        return "backup list | tasks | create <full|templates [gruppe]|worlds <gruppe> <server> [wrapper]> | restore <datei> [wrapper] | delete <datei>";
    }
}

package de.kallifabio.cloud.commands.core;

import de.kallifabio.cloud.commands.BaseCloudCommand;

import java.util.Map;

public class ModulesCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var manager = master().getModuleManager();
        String sub = args.length == 0 ? "list" : args[0].toLowerCase();
        switch (sub) {
            case "list" -> {
                for (Map<String, Object> m : manager.list()) {
                    String state = Boolean.TRUE.equals(m.get("enabled")) ? "AKTIV" : "AUS";
                    info(m.get("name") + " v" + m.get("version") + "  [" + state + "]"
                            + (Boolean.TRUE.equals(m.get("builtIn")) ? " (eingebaut)" : "")
                            + (m.get("error") == null ? "" : "  FEHLER: " + m.get("error")));
                }
            }
            case "reload" -> {
                manager.reload();
                info("Module neu geladen.");
            }
            case "trust" -> {
                if (args.length < 2) {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
                try {
                    info(manager.trust(args[1]) ? "Modul " + args[1] + " vertraut und aktiviert."
                            : "Modul unbekannt, eingebaut oder Aktivierung fehlgeschlagen.");
                } catch (java.io.IOException e) {
                    error("Trust-Datei nicht schreibbar: " + e.getMessage());
                    return false;
                }
            }
            case "enable", "disable" -> {
                if (args.length < 2) {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
                boolean changed = sub.equals("enable") ? manager.enableModule(args[1]) : manager.disableModule(args[1]);
                info(changed ? "Modul " + args[1] + " " + (sub.equals("enable") ? "aktiviert." : "deaktiviert.")
                        : "Keine Aenderung (Modul unbekannt oder schon im Zielzustand).");
            }
            default -> {
                warn("Nutzung: " + getUsage());
                return false;
            }
        }
        return true;
    }

    @Override
    public String getDescription() {
        return "Zeigt und verwaltet Cloud-Module (modules/*.jar und eingebaute).";
    }

    @Override
    public String getUsage() {
        return "modules [list | reload | trust <name> | enable <name> | disable <name>]";
    }
}

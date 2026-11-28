package de.kallifabio.cloud.commands.core;

import de.kallifabio.cloud.commands.BaseCloudCommand;

public class NetworkMaintenanceCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var maintenance = master().getNetworkMaintenance();
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        switch (sub) {
            case "on" -> {
                maintenance.setEnabled(true, "console");
                info("Netzwerk-Wartung AKTIV. Nur Whitelist/Bypass kommt noch auf die Proxys.");
            }
            case "off" -> {
                maintenance.setEnabled(false, "console");
                info("Netzwerk-Wartung beendet.");
            }
            case "add" -> {
                if (args.length < 2) {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
                info(maintenance.addToWhitelist(args[1]) ? args[1] + " zur Whitelist hinzugefuegt." : "Schon vorhanden.");
            }
            case "remove" -> {
                if (args.length < 2) {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
                info(maintenance.removeFromWhitelist(args[1]) ? args[1] + " entfernt." : "Nicht auf der Whitelist.");
            }
            case "status", "list" -> {
                info("Wartung: " + (maintenance.isEnabled() ? "AKTIV" : "aus"));
                info("Whitelist: " + maintenance.whitelist());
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
        return "Netzwerkweiter Wartungsmodus fuer alle Proxys (Syncproxy).";
    }

    @Override
    public String getUsage() {
        return "networkmaintenance [status | on | off | add <name|uuid> | remove <name|uuid>]";
    }
}

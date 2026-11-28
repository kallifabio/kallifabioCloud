package de.kallifabio.cloud.commands.core;

import de.kallifabio.cloud.Launcher;
import de.kallifabio.cloud.commands.BaseCloudCommand;
import de.kallifabio.cloud.master.security.ApiKeyStore;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;

/** Key- und Rollenverwaltung ueber die lokale Konsole (die Konsole ist vertrauenswuerdig, kein OWNER-Key noetig). */
public class ApiKeyCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        var api = Launcher.getApiServer();
        if (api == null) {
            error("Die API ist nicht gestartet.");
            return false;
        }
        ApiKeyStore store = api.getKeyStore();
        String sub = args.length == 0 ? "list" : args[0].toLowerCase();
        try {
            switch (sub) {
                case "list" -> {
                    for (Map<String, Object> key : store.list()) {
                        info(key.get("id") + "  " + key.get("name") + "  role=" + key.get("role")
                                + "  " + key.get("prefix") + "...  revoked=" + key.get("revoked")
                                + "  lastUsed=" + key.get("lastUsedAt"));
                    }
                    store.roles().forEach((name, perms) -> info("Rolle " + name + ": " + perms));
                }
                case "create" -> {
                    if (args.length < 3) {
                        warn("Nutzung: " + getUsage());
                        return false;
                    }
                    long days = args.length > 3 ? Long.parseLong(args[3]) : 0L;
                    long expiresAt = days > 0 ? System.currentTimeMillis() + days * 86_400_000L : 0L;
                    ApiKeyStore.CreatedKey created = store.create(args[1], args[2], expiresAt, "console:" + sender);
                    info("Key erstellt (wird nur jetzt angezeigt): " + created.plainKey());
                }
                case "revoke" -> {
                    if (args.length < 2) {
                        warn("Nutzung: " + getUsage());
                        return false;
                    }
                    info(store.revoke(args[1]) ? "Key widerrufen." : "Key nicht gefunden.");
                }
                case "rotate" -> {
                    if (args.length < 2) {
                        warn("Nutzung: " + getUsage());
                        return false;
                    }
                    ApiKeyStore.CreatedKey rotated = store.rotate(args[1], "console:" + sender);
                    info("Neuer Key fuer " + rotated.key().name + " (wird nur jetzt angezeigt, der alte ist ungueltig): " + rotated.plainKey());
                }
                case "role" -> {
                    if (args.length < 3) {
                        warn("Nutzung: apikey role <name> <perm1,perm2,...>  |  apikey role <name> delete");
                        return false;
                    }
                    if ("delete".equalsIgnoreCase(args[2])) {
                        info(store.deleteRole(args[1]) ? "Rolle geloescht." : "Rolle nicht gefunden.");
                    } else {
                        store.defineRole(args[1], new LinkedHashSet<>(Arrays.asList(args[2].split(","))));
                        info("Rolle " + args[1] + " gespeichert.");
                    }
                }
                default -> {
                    warn("Nutzung: " + getUsage());
                    return false;
                }
            }
        } catch (IllegalArgumentException e) {
            error(e.getMessage());
            return false;
        }
        return true;
    }

    @Override
    public String getDescription() {
        return "Verwaltet benannte API-Keys und eigene Rollen.";
    }

    @Override
    public String getUsage() {
        return "apikey list | create <name> <rolle> [tage] | revoke <id|name> | rotate <id|name> | role <name> <perms|delete>";
    }
}

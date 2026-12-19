package de.kallifabio.cloud.commands.server;

import de.kallifabio.cloud.commands.BaseCloudCommand;

public class PersistentCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var registry = master().getPersistentServers();
        if (args.length >= 2 && "release".equalsIgnoreCase(args[0])) {
            var instance = master().getRunningServers().get(args[1]);
            if (instance != null && !"OFFLINE".equalsIgnoreCase(instance.status)) {
                warn(args[1] + " laeuft noch - erst stoppen.");
            } else if (registry.release(args[1])) {
                info(args[1] + " ist vom Wrapper geloest. Seine Dateien liegen weiter dort; der naechste Start beginnt"
                        + " auf einem beliebigen Wrapper.");
            } else {
                warn(args[1] + " hat keine feste Zuordnung.");
            }
            return true;
        }
        var pins = registry.all();
        if (pins.isEmpty()) {
            info("Noch keine persistenten Server. Persistent sind Gruppen mit Dynamic: false (ausser Proxys)"
                    + " oder ServerGroup.<Name>.Persistent: true.");
        }
        var waiting = master().getWaitingPersistentServers();
        pins.forEach((name, pin) -> info(name + " | Gruppe " + pin.group() + " | Wrapper " + pin.wrapperId()
                + " | Port " + pin.port() + (waiting.containsKey(name) ? " | WARTET auf den Wrapper" : "")));
        return true;
    }

    @Override
    public String getDescription() {
        return "Zeigt persistente Server mit ihrem festen Wrapper oder loest eine Zuordnung.";
    }

    @Override
    public String getUsage() {
        return "persistent [release <server>]";
    }
}

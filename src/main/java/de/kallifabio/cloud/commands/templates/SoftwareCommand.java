package de.kallifabio.cloud.commands.templates;

import de.kallifabio.cloud.commands.BaseCloudCommand;

public class SoftwareCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var software = master().getSoftwareManager();
        if (args.length >= 2 && ("download".equalsIgnoreCase(args[0]) || "update".equalsIgnoreCase(args[0]))) {
            info("Lade Software fuer " + args[1] + " ...");
            software.install(args[1], "update".equalsIgnoreCase(args[0])).whenComplete((result, error) -> {
                if (error == null) {
                    info(result);
                } else {
                    warn("Download fehlgeschlagen: " + error.getMessage());
                }
            });
            return true;
        }
        software.status().forEach(entry -> info(entry.get("group") + " | Quelle " + text(entry.get("source"))
                + " | Version " + text(entry.get("version")) + " | Template " + entry.get("jars")
                + (String.valueOf(entry.get("installed")).isEmpty() ? "" : " | geladen: " + entry.get("installed"))
                + (Boolean.TRUE.equals(entry.get("downloading")) ? " | laedt gerade" : "")));
        return true;
    }

    private static String text(Object value) {
        String text = String.valueOf(value);
        return text.isEmpty() ? "-" : text;
    }

    @Override
    public String getDescription() {
        return "Zeigt die Server-Software der Gruppen, laedt fehlende oder aktualisiert sie.";
    }

    @Override
    public String getUsage() {
        return "software [download|update <group>]";
    }
}

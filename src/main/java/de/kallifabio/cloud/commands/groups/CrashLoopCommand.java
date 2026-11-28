package de.kallifabio.cloud.commands.groups;

import de.kallifabio.cloud.commands.BaseCloudCommand;

import java.util.List;
import java.util.Map;

public class CrashLoopCommand extends BaseCloudCommand {
    @Override
    public boolean execute(String sender, String[] args) {
        if (!ensureMaster()) return false;
        var guard = master().getCrashLoopGuard();
        if (args.length >= 2 && "resume".equalsIgnoreCase(args[0])) {
            if (guard.resume(args[1], "manual resume by " + sender)) {
                info("Gruppe " + args[1] + " freigegeben. Autoscaling startet wieder Server.");
            } else {
                warn("Gruppe " + args[1] + " ist nicht pausiert.");
            }
            return true;
        }
        List<Map<String, Object>> paused = guard.pausedSnapshot();
        if (paused.isEmpty()) {
            info("Keine Gruppe ist wegen eines Crash-Loops pausiert.");
        }
        for (Map<String, Object> entry : paused) {
            info("PAUSIERT: " + entry.get("group") + " (" + entry.get("crashes") + " Abstuerze, zuletzt "
                    + entry.get("lastServer") + ")");
        }
        info("Schwelle: " + guard.state().get("threshold") + " Abstuerze in "
                + guard.state().get("windowSeconds") + "s");
        return true;
    }

    @Override
    public String getDescription() {
        return "Zeigt pausierte Gruppen (Crash-Loop) oder gibt eine Gruppe wieder frei.";
    }

    @Override
    public String getUsage() {
        return "crashloop [resume <group>]";
    }
}

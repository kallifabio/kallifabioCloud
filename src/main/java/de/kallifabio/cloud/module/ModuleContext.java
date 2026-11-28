package de.kallifabio.cloud.module;

import de.kallifabio.cloud.commands.Command;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.Master;
import de.kallifabio.cloud.master.events.CloudEvent;

import java.nio.file.Path;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Zugang eines Moduls zum Core. Alles hier Registrierte wird beim Deaktivieren automatisch entfernt. */
public final class ModuleContext {

    private final ModuleManager manager;
    private final ModuleManager.LoadedModule module;

    ModuleContext(ModuleManager manager, ModuleManager.LoadedModule module) {
        this.manager = manager;
        this.module = module;
    }

    public String getName() {
        return module.name();
    }

    public String getVersion() {
        return module.version();
    }

    /** Eigener Datenordner {@code modules/<name>/} (wird bei Bedarf angelegt). */
    public Path getDataFolder() {
        return manager.dataFolderFor(module.name());
    }

    public Master getMaster() {
        return manager.master();
    }

    public void info(String message) {
        CentralLogger.info("Module/" + module.name(), message);
    }

    public void warn(String message) {
        CentralLogger.warn("Module/" + module.name(), message);
    }

    public void error(String message, Throwable error) {
        CentralLogger.error("Module/" + module.name(), message, error);
    }

    public void registerCommand(String name, Command command) {
        manager.registerCommand(module, name, command);
    }

    public void registerRoute(String subPath, ModuleRoute route) {
        manager.registerRoute(module, subPath, route);
    }

    /** Hoert auf alle Cloud-Events (SERVER_CRASH, GROUP_CRASH_LOOP_PAUSED, ...). */
    public void onEvent(Consumer<CloudEvent> listener) {
        manager.registerEventListener(module, listener);
    }

    public ScheduledFuture<?> schedule(Runnable task, long initialDelay, long period, TimeUnit unit) {
        return manager.schedule(module, task, initialDelay, period, unit);
    }
}

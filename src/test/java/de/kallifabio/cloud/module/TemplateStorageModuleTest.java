package de.kallifabio.cloud.module;

import de.kallifabio.cloud.commands.CommandHandler;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.module.builtin.TemplateStorageModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplateStorageModuleTest {

    @TempDir
    Path temp;

    @Test
    void registersCommandAndRoutesAndNeedsPostToTransfer() {
        CommandHandler previous = ConsoleScreenManager.getCommandHandler();
        CommandHandler handler = new CommandHandler();
        ConsoleScreenManager.setCommandHandler(handler);
        ModuleManager manager = new ModuleManager(null, temp, false);
        try {
            manager.registerBuiltIn("TemplateStorage", "1.0", "test", new TemplateStorageModule());
            manager.loadAll();
            assertTrue(handler.hasCommand("templatestorage"));
            for (String action : List.of("push", "pull")) {
                ModuleRoute route = manager.findRoute("templatestorage", action);
                assertNotNull(route);
                // GET ist mit dem Leserecht erreichbar und darf deshalb nichts veraendern.
                assertThrows(IllegalArgumentException.class, () -> route.handle(
                        new ModuleRoute.Request("GET", action, Map.of("template", "all"), Map.of())));
            }
            assertNotNull(manager.findRoute("templatestorage", "status"));
            assertNotNull(manager.findRoute("templatestorage", "list"));
        } finally {
            manager.unloadAll();
            assertFalse(handler.hasCommand("templatestorage"));
            ConsoleScreenManager.setCommandHandler(previous);
        }
    }
}

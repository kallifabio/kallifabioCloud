package de.kallifabio.cloud.module;

import com.google.gson.Gson;
import de.kallifabio.cloud.commands.Command;
import de.kallifabio.cloud.commands.CommandHandler;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.Master;
import de.kallifabio.cloud.master.events.CloudEvent;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/**
 * Laedt Erweiterungen aus {@code modules/*.jar} sowie fest eingebaute Module (z.B. Cloudflare-DNS), die dieselbe
 * API nutzen. Jedes Modul bekommt einen eigenen ClassLoader und wird beim Deaktivieren vollstaendig aufgeraeumt.
 */
public final class ModuleManager {

    private final Path moduleDir;
    private final Boolean requireTrustOverride;
    private final Master master;
    private final Gson gson = new Gson();
    private final Map<String, LoadedModule> modules = new LinkedHashMap<>();
    private final Map<String, CloudModule> builtIns = new LinkedHashMap<>();
    private final Map<String, String[]> builtInInfo = new LinkedHashMap<>();
    private final Map<String, List<Runnable>> unregisterByModule = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    public ModuleManager(Master master) {
        this(master, Path.of("modules"), null);
    }

    /** @param requireTrustOverride null = aus der Config lesen (Standard: Trust erforderlich) */
    ModuleManager(Master master, Path moduleDir, Boolean requireTrustOverride) {
        this.master = master;
        this.moduleDir = moduleDir;
        this.requireTrustOverride = requireTrustOverride;
    }

    private boolean requireTrust() {
        if (requireTrustOverride != null) {
            return requireTrustOverride;
        }
        return master == null || master.getConfigManager() == null || master.getConfigManager().isModuleTrustRequired();
    }

    private Path trustFile() {
        return moduleDir.resolve("trusted-hashes.txt");
    }

    private java.util.Set<String> trustedHashes() {
        try {
            if (!Files.isRegularFile(trustFile())) {
                return java.util.Set.of();
            }
            java.util.Set<String> hashes = new java.util.HashSet<>();
            for (String line : Files.readAllLines(trustFile(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                hashes.add(trimmed.split("\\s+")[0].toLowerCase(Locale.ROOT));
            }
            return hashes;
        } catch (IOException e) {
            return java.util.Set.of();
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Vertraut dem aktuellen Stand eines Modul-JARs (SHA-256). Aendert sich das JAR, muss neu vertraut werden. */
    public synchronized boolean trust(String moduleName) throws IOException {
        LoadedModule module = modules.get(moduleName.toLowerCase(Locale.ROOT));
        if (module == null || module.builtIn || module.sha256 == null) {
            return false;
        }
        Files.createDirectories(moduleDir);
        Files.writeString(trustFile(), module.sha256 + "  " + module.jar.getFileName() + "  # " + module.name() + "\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        module.trusted = true;
        module.error = null;
        enable(module);
        return module.enabled;
    }

    Master master() {
        return master;
    }

    // ------------------------------------------------------------------ lifecycle

    public synchronized void registerBuiltIn(String name, String version, String description, CloudModule module) {
        builtIns.put(name, module);
        builtInInfo.put(name, new String[]{version, description});
    }

    /** Laedt alle Module (eingebaute und JARs) und aktiviert sie in Abhaengigkeits-Reihenfolge. */
    public synchronized void loadAll() {
        if (scheduler == null || scheduler.isShutdown()) {
            scheduler = Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "module-scheduler");
                t.setDaemon(true);
                return t;
            });
        }
        builtIns.forEach((name, instance) -> {
            String[] info = builtInInfo.get(name);
            LoadedModule loaded = new LoadedModule(name, info[0], info[1], List.of(), true);
            loaded.instance = instance;
            modules.put(name.toLowerCase(Locale.ROOT), loaded);
        });
        discoverJarModules();
        enableInOrder();
    }

    public synchronized void unloadAll() {
        List<LoadedModule> reversed = new ArrayList<>(modules.values());
        java.util.Collections.reverse(reversed);
        for (LoadedModule module : reversed) {
            disable(module);
        }
        modules.clear();
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    public synchronized void reload() {
        unloadAll();
        loadAll();
    }

    public synchronized boolean disableModule(String name) {
        LoadedModule module = modules.get(name.toLowerCase(Locale.ROOT));
        if (module == null || !module.enabled) {
            return false;
        }
        disable(module);
        return true;
    }

    public synchronized boolean enableModule(String name) {
        LoadedModule module = modules.get(name.toLowerCase(Locale.ROOT));
        if (module == null || module.enabled) {
            return false;
        }
        enable(module);
        return module.enabled;
    }

    private void discoverJarModules() {
        if (!Files.isDirectory(moduleDir)) {
            try {
                Files.createDirectories(moduleDir);
            } catch (IOException ignored) {
            }
            return;
        }
        try (Stream<Path> jars = Files.list(moduleDir)) {
            for (Path jar : jars.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList()) {
                loadJar(jar);
            }
        } catch (IOException e) {
            CentralLogger.warn("Modules", "Konnte modules/ nicht lesen: " + e.getMessage());
        }
    }

    private void loadJar(Path jar) {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            ZipEntry entry = jarFile.getEntry("module.json");
            if (entry == null) {
                CentralLogger.warn("Modules", jar.getFileName() + " hat keine module.json - uebersprungen");
                return;
            }
            Descriptor descriptor;
            try (InputStream in = jarFile.getInputStream(entry)) {
                descriptor = gson.fromJson(new String(in.readAllBytes(), StandardCharsets.UTF_8), Descriptor.class);
            }
            if (descriptor == null || descriptor.name == null || descriptor.main == null
                    || !descriptor.name.matches("[A-Za-z0-9_-]{2,32}")) {
                CentralLogger.warn("Modules", jar.getFileName() + ": module.json braucht name ([A-Za-z0-9_-]) und main");
                return;
            }
            String key = descriptor.name.toLowerCase(Locale.ROOT);
            if (modules.containsKey(key)) {
                CentralLogger.warn("Modules", "Modul " + descriptor.name + " existiert bereits - " + jar.getFileName() + " ignoriert");
                return;
            }
            LoadedModule loaded = new LoadedModule(descriptor.name,
                    descriptor.version == null ? "0" : descriptor.version,
                    descriptor.description == null ? "" : descriptor.description,
                    descriptor.depends == null ? List.of() : descriptor.depends, false);
            loaded.jar = jar;
            loaded.main = descriptor.main;
            loaded.sha256 = sha256(jar);
            loaded.capabilities = descriptor.capabilities == null ? java.util.Set.of()
                    : new java.util.HashSet<>(descriptor.capabilities);
            loaded.trusted = !requireTrust() || trustedHashes().contains(loaded.sha256);
            modules.put(key, loaded);
        } catch (Exception e) {
            CentralLogger.error("Modules", "Konnte " + jar.getFileName() + " nicht lesen: " + e.getMessage(), e);
        }
    }

    private void enableInOrder() {
        List<LoadedModule> pending = new ArrayList<>(modules.values());
        pending.removeIf(m -> m.enabled);
        for (LoadedModule module : new ArrayList<>(pending)) {
            if (!module.builtIn && !module.trusted) {
                module.error = "Nicht vertrauenswuerdig (SHA-256 " + module.sha256.substring(0, 12) + "...): erst pruefen, dann 'modules trust " + module.name() + "'";
                CentralLogger.warn("Modules", "Modul " + module.name() + " wird nicht geladen: " + module.error);
                pending.remove(module);
            }
        }
        boolean progress = true;
        while (!pending.isEmpty() && progress) {
            progress = false;
            for (LoadedModule module : new ArrayList<>(pending)) {
                boolean ready = true;
                for (String dep : module.depends) {
                    LoadedModule other = modules.get(dep.toLowerCase(Locale.ROOT));
                    if (other == null) {
                        module.error = "Abhaengigkeit fehlt: " + dep;
                        ready = false;
                    } else if (!other.enabled) {
                        ready = false;
                    }
                }
                if (ready) {
                    enable(module);
                    pending.remove(module);
                    progress = true;
                }
            }
        }
        for (LoadedModule module : pending) {
            if (module.error == null) {
                module.error = "Abhaengigkeiten konnten nicht aktiviert werden";
            }
            CentralLogger.warn("Modules", "Modul " + module.name() + " nicht aktiviert: " + module.error);
        }
    }

    private void enable(LoadedModule module) {
        try {
            if (module.instance == null) {
                URLClassLoader loader = new URLClassLoader(new URL[]{module.jar.toUri().toURL()},
                        getClass().getClassLoader());
                module.loader = loader;
                Class<?> type = loader.loadClass(module.main);
                if (!CloudModule.class.isAssignableFrom(type)) {
                    throw new IllegalStateException(module.main + " erweitert CloudModule nicht");
                }
                module.instance = (CloudModule) type.getDeclaredConstructor().newInstance();
            }
            module.context = new ModuleContext(this, module);
            module.instance.attach(module.context);
            module.instance.onEnable();
            module.enabled = true;
            module.error = null;
            CentralLogger.info("Modules", "Modul aktiviert: " + module.name() + " v" + module.version());
        } catch (Throwable t) {
            module.error = t.getClass().getSimpleName() + ": " + t.getMessage();
            CentralLogger.error("Modules", "Modul " + module.name() + " konnte nicht aktiviert werden", t);
            cleanup(module);
        }
    }

    private void disable(LoadedModule module) {
        if (module.enabled && module.instance != null) {
            try {
                module.instance.onDisable();
            } catch (Throwable t) {
                CentralLogger.error("Modules", "onDisable von " + module.name() + " fehlgeschlagen", t);
            }
        }
        cleanup(module);
        module.enabled = false;
        if (!module.builtIn) {
            module.instance = null;
        }
        CentralLogger.info("Modules", "Modul deaktiviert: " + module.name());
    }

    private void cleanup(LoadedModule module) {
        List<Runnable> actions = unregisterByModule.remove(module.name());
        if (actions != null) {
            actions.forEach(action -> {
                try {
                    action.run();
                } catch (Exception ignored) {
                }
            });
        }
        module.routes.clear();
        if (module.loader != null) {
            try {
                module.loader.close();
            } catch (IOException ignored) {
            }
            module.loader = null;
        }
    }

    // ------------------------------------------------------------------ registrations (via ModuleContext)

    Path dataFolderFor(String moduleName) {
        Path dir = moduleDir.resolve(moduleName);
        try {
            Files.createDirectories(dir);
        } catch (IOException ignored) {
        }
        return dir;
    }

    void registerCommand(LoadedModule module, String name, Command command) {
        requireCapability(module, "commands");
        CommandHandler handler = ConsoleScreenManager.getCommandHandler();
        if (handler == null) {
            throw new IllegalStateException("CommandHandler not ready");
        }
        if (handler.hasCommand(name)) {
            throw new IllegalArgumentException("Befehl existiert bereits: " + name);
        }
        handler.registerCommand(name, command);
        track(module, () -> handler.unregisterCommand(name));
    }

    void registerRoute(LoadedModule module, String subPath, ModuleRoute route) {
        requireCapability(module, "routes");
        String normalized = subPath == null ? "" : subPath.replaceAll("^/+|/+$", "");
        module.routes.put(normalized, route);
    }

    void registerEventListener(LoadedModule module, Consumer<CloudEvent> listener) {
        requireCapability(module, "events");
        Runnable remover = master.getEventTimelineService().addListener(listener);
        track(module, remover);
    }

    ScheduledFuture<?> schedule(LoadedModule module, Runnable task, long initialDelay, long period, TimeUnit unit) {
        requireCapability(module, "scheduler");
        ScheduledFuture<?> future = scheduler.scheduleWithFixedDelay(() -> {
            if (master != null && !master.isPrimaryMaster()) {
                return; // Standby: Module duerfen nichts nach aussen aendern (z.B. DNS)
            }
            try {
                task.run();
            } catch (Throwable t) {
                CentralLogger.error("Module/" + module.name(), "Geplante Aufgabe fehlgeschlagen", t);
            }
        }, initialDelay, period, unit);
        track(module, () -> future.cancel(false));
        return future;
    }

    /** Module duerfen nur nutzen, was in module.json unter "capabilities" steht (eingebaute Module alles). */
    private void requireCapability(LoadedModule module, String capability) {
        if (!module.builtIn && !module.capabilities.contains(capability)) {
            throw new SecurityException("Module " + module.name() + " did not declare capability '" + capability + "' in module.json");
        }
    }

    private void track(LoadedModule module, Runnable undo) {
        unregisterByModule.computeIfAbsent(module.name(), k -> new ArrayList<>()).add(undo);
    }

    // ------------------------------------------------------------------ queries (REST / command)

    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (LoadedModule module : modules.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", module.name());
            item.put("version", module.version());
            item.put("description", module.description);
            item.put("builtIn", module.builtIn);
            item.put("enabled", module.enabled);
            item.put("depends", module.depends);
            item.put("routes", new ArrayList<>(module.routes.keySet()));
            item.put("error", module.error);
            item.put("trusted", module.builtIn || module.trusted);
            item.put("sha256", module.sha256);
            item.put("capabilities", module.builtIn ? java.util.List.of("*") : new java.util.TreeSet<>(module.capabilities));
            result.add(item);
        }
        return result;
    }

    /** Sucht die Route {@code /api/v1/modules/<name>/<sub>}. Gibt null zurueck, wenn es keine gibt. */
    public synchronized ModuleRoute findRoute(String moduleName, String subPath) {
        LoadedModule module = modules.get(moduleName.toLowerCase(Locale.ROOT));
        if (module == null || !module.enabled) {
            return null;
        }
        return module.routes.get(subPath == null ? "" : subPath.replaceAll("^/+|/+$", ""));
    }

    // ------------------------------------------------------------------ types

    static final class LoadedModule {
        private final String name;
        private final String version;
        final String description;
        final List<String> depends;
        final boolean builtIn;
        final Map<String, ModuleRoute> routes = new ConcurrentHashMap<>();
        Path jar;
        String main;
        String sha256;
        boolean trusted = true;
        java.util.Set<String> capabilities = java.util.Set.of();
        URLClassLoader loader;
        CloudModule instance;
        ModuleContext context;
        volatile boolean enabled;
        String error;

        LoadedModule(String name, String version, String description, List<String> depends, boolean builtIn) {
            this.name = name;
            this.version = version;
            this.description = description;
            this.depends = depends;
            this.builtIn = builtIn;
        }

        String name() {
            return name;
        }

        String version() {
            return version;
        }
    }

    private static final class Descriptor {
        String name;
        String version;
        String main;
        String description;
        List<String> depends;
        List<String> capabilities;
    }
}

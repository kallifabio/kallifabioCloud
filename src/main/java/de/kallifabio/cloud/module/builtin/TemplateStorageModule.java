package de.kallifabio.cloud.module.builtin;

import de.kallifabio.cloud.commands.BaseCloudCommand;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.module.CloudModule;
import de.kallifabio.cloud.module.ModuleRoute;
import de.kallifabio.cloud.module.builtin.storage.RemoteStore;
import de.kallifabio.cloud.module.builtin.storage.StorageSettings;
import de.kallifabio.cloud.module.builtin.storage.TemplateStorageSync;
import de.kallifabio.cloud.module.builtin.storage.TemplateStorageSync.Result;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Gleicht {@code templates/} mit einem S3-kompatiblen Speicher oder einem SFTP-Server ab. Ohne
 * {@code CloudMaster.TemplateStorage.Type} (none) passiert nichts.
 *
 * Config (config/CloudSystem_Config.yml):
 * <pre>
 * CloudMaster.TemplateStorage.Type: none            # none | s3 | sftp
 * CloudMaster.TemplateStorage.AutoPullMinutes: 0    # 0 = aus
 * CloudMaster.TemplateStorage.S3.{Endpoint, Region, Bucket, Prefix, AccessKey, SecretKey, PathStyle}
 * CloudMaster.TemplateStorage.Sftp.{Host, Port, Username, Password, PrivateKey, Path, HostKeyFingerprint}
 * CloudMaster.TemplateStorage.Sftp.InsecureAcceptAnyHostKey: false
 * </pre>
 */
public final class TemplateStorageModule extends CloudModule {

    private static final String USAGE = "templatestorage [status | list | push <template|all> | pull <template|all>]";

    private final TemplateStorageSync sync = new TemplateStorageSync(Path.of(""));
    private volatile long lastRunAt;
    private volatile String lastResult = "not run yet";
    private long lastAutoPull;

    @Override
    public void onEnable() throws Exception {
        sync.recover();
        context().registerCommand("templatestorage", new BaseCloudCommand() {
            @Override
            public boolean execute(String sender, String[] args) {
                String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
                try {
                    switch (sub) {
                        case "status" -> info("TemplateStorage: " + status());
                        case "list" -> list().forEach(item -> info(describe(item)));
                        case "push", "pull" -> {
                            if (args.length < 2) {
                                warn("Nutzung: " + USAGE);
                                return false;
                            }
                            List<Result> results = transfer(sub, args[1], "console");
                            if (results.isEmpty()) {
                                info("Keine Templates gefunden.");
                            }
                            results.forEach(result -> {
                                String line = result.template() + ": " + result.status() + " - " + result.message();
                                if (result.failed()) {
                                    error(line);
                                } else {
                                    info(line);
                                }
                            });
                            return results.stream().noneMatch(Result::failed);
                        }
                        default -> {
                            warn("Nutzung: " + USAGE);
                            return false;
                        }
                    }
                    return true;
                } catch (IOException | IllegalArgumentException e) {
                    error("TemplateStorage: " + e.getMessage());
                    return false;
                }
            }

            @Override
            public String getDescription() {
                return "Templates auf S3/SFTP sichern und von dort holen.";
            }

            @Override
            public String getUsage() {
                return USAGE;
            }
        });
        context().registerRoute("status", request -> status());
        context().registerRoute("list", request -> Map.of("templates", list()));
        context().registerRoute("push", request -> route("push", request));
        context().registerRoute("pull", request -> route("pull", request));
        // Jede Minute pruefen, damit eine geaenderte Config ohne Modul-Neustart gilt.
        context().schedule(this::autoPull, 1, 1, TimeUnit.MINUTES);
    }

    private static String describe(Map<String, Object> item) {
        String where = Boolean.TRUE.equals(item.get("local"))
                ? (Boolean.TRUE.equals(item.get("remote")) ? "lokal + Speicher" : "nur lokal") : "nur Speicher";
        return item.get("template") + "  [" + where + "]"
                + (Boolean.TRUE.equals(item.get("remoteChanged")) ? "  Speicher neuer/unbekannt" : "")
                + (item.get("error") == null ? "" : "  FEHLER: " + item.get("error"));
    }

    private StorageSettings settings() {
        return StorageSettings.read(context().getMaster().getConfigManager().getMasterConfigData());
    }

    private Map<String, Object> status() {
        StorageSettings settings = settings();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("type", settings.type());
        status.put("ready", settings.problem() == null);
        status.put("problem", settings.problem());
        status.put("target", settings.target());
        status.put("autoPullMinutes", settings.autoPullMinutes());
        status.put("lastRunAt", lastRunAt);
        status.put("lastResult", lastResult);
        return status;
    }

    private List<Map<String, Object>> list() throws IOException {
        StorageSettings settings = settings();
        try (RemoteStore store = settings.open()) {
            return sync.list(store, settings.target());
        }
    }

    /** Lesende API-Keys duerfen GET; deshalb aendern push/pull nur per POST etwas. */
    private Map<String, Object> route(String action, ModuleRoute.Request request) throws IOException {
        if (!"POST".equals(request.method())) {
            throw new IllegalArgumentException(action + " requires POST");
        }
        Object template = request.body().get("template");
        if (template == null) {
            throw new IllegalArgumentException("template (name or 'all') is required");
        }
        String problem = settings().problem();
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        return Map.of("results", transfer(action, template.toString(), "api"));
    }

    private List<Result> transfer(String action, String template, String actor) throws IOException {
        StorageSettings settings = settings();
        List<Result> results;
        try (RemoteStore store = settings.open()) {
            results = "push".equals(action)
                    ? sync.push(store, settings.target(), template)
                    : sync.pull(store, settings.target(), template);
        } catch (IOException e) {
            remember(action + " failed: " + e.getMessage());
            throw e;
        }
        long changed = results.stream()
                .filter(result -> "pushed".equals(result.status()) || "pulled".equals(result.status())).count();
        long failed = results.stream().filter(Result::failed).count();
        remember(action + " " + template + ": " + changed + " changed, " + failed + " failed");
        if (!"auto".equals(actor) || changed > 0) {
            CentralLogger.audit(actor, "template_storage_" + action,
                    template + " changed=" + changed + " failed=" + failed);
        }
        return results;
    }

    private void remember(String result) {
        lastRunAt = System.currentTimeMillis();
        lastResult = result;
    }

    private void autoPull() {
        StorageSettings settings = settings();
        long now = System.currentTimeMillis();
        if (!settings.enabled() || settings.autoPullMinutes() <= 0
                || now - lastAutoPull < settings.autoPullMinutes() * 60_000L - 5_000L) {
            return;
        }
        lastAutoPull = now;
        try {
            for (Result result : transfer("pull", TemplateStorageSync.ALL, "auto")) {
                if (result.failed()) {
                    context().warn("Auto-pull " + result.template() + ": " + result.message());
                } else if ("pulled".equals(result.status())) {
                    context().info("Template " + result.template() + " aktualisiert (" + result.message() + ")");
                }
            }
        } catch (IOException e) {
            context().warn("Auto-pull failed: " + e.getMessage());
        }
    }
}

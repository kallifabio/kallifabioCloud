package de.kallifabio.cloud.master.security;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Permission-Modell der REST-API.
 *
 * Eingebaute Rollen (VIEWER < OPERATOR < ADMIN < OWNER) verhalten sich wie bisher: jede Permission hat ein
 * Mindest-Level. Eigene Rollen (siehe {@link ApiKeyStore}) bekommen stattdessen explizite Permissions, z.B.
 * {@code read, players.write, selectors.write} fuer ein Lobby-Plugin, das keinen vollen ADMIN-Key braucht.
 * Wildcards: {@code *} und {@code servers.*}.
 */
public final class ApiPermissions {

    public static final String READ = "read";
    public static final String SERVERS_CONTROL = "servers.control";
    public static final String WRAPPERS_DRAIN = "wrappers.drain";
    public static final String ALERTS_CLEAR = "alerts.clear";
    public static final String WEBHOOK_TEST = "webhook.test";
    public static final String CONSOLE_SEND = "console.send";
    public static final String BACKUPS_CREATE = "backups.create";
    public static final String BACKUPS_RESTORE = "backups.restore";
    public static final String RECOVERY_MANAGE = "recovery.manage";
    public static final String GROUPS_MANAGE = "groups.manage";
    public static final String TEMPLATES_MANAGE = "templates.manage";
    public static final String CONFIG_WRITE = "config.write";
    public static final String FILES_READ = "files.read";
    public static final String FILES_WRITE = "files.write";
    public static final String PLAYERS_WRITE = "players.write";
    public static final String EVENTS_WRITE = "events.write";
    public static final String SELECTORS_WRITE = "selectors.write";
    public static final String PERMISSIONS_MANAGE = "permissions.manage";
    public static final String MODULES_MANAGE = "modules.manage";
    public static final String AUDIT_READ = "audit.read";
    public static final String KEYS_MANAGE = "keys.manage";
    public static final String ADMIN = "admin";

    /** Mindest-Level der eingebauten Rollen (1=VIEWER, 2=OPERATOR, 3=ADMIN, 4=OWNER). */
    private static final Map<String, Integer> MIN_LEVEL = Map.ofEntries(
            Map.entry(READ, 1),
            Map.entry(SERVERS_CONTROL, 2),
            Map.entry(WRAPPERS_DRAIN, 2),
            Map.entry(ALERTS_CLEAR, 2),
            Map.entry(WEBHOOK_TEST, 2),
            Map.entry(CONSOLE_SEND, 2),
            Map.entry(BACKUPS_CREATE, 2),
            Map.entry(KEYS_MANAGE, 4)
    );

    /** Feste Rollen fuer die eigenen Cloud-Plugins: genau das, was sie aufrufen, nichts Administratives. */
    public static final Map<String, Set<String>> PLUGIN_ROLES = Map.of(
            "plugin-proxy", Set.of(READ, PLAYERS_WRITE, EVENTS_WRITE),
            "plugin-lobby", Set.of(READ, PLAYERS_WRITE, SELECTORS_WRITE, EVENTS_WRITE));

    private static final Set<String> BUILT_IN_ROLES = Set.of("VIEWER", "OPERATOR", "ADMIN", "OWNER");

    private ApiPermissions() {
    }

    public static boolean isBuiltInRole(String role) {
        return role != null && BUILT_IN_ROLES.contains(role.toUpperCase(Locale.ROOT));
    }

    public static int roleLevel(String role) {
        if (role == null) {
            return 0;
        }
        return switch (role.toUpperCase(Locale.ROOT)) {
            case "OWNER" -> 4;
            case "ADMIN" -> 3;
            case "OPERATOR" -> 2;
            case "VIEWER" -> 1;
            default -> 0;
        };
    }

    public static int minLevel(String permission) {
        return MIN_LEVEL.getOrDefault(permission, 3);
    }

    /** Die fuer einen Request noetige Permission. {@code mutating} kommt aus der bestehenden Mutations-Erkennung. */
    public static String required(String path, boolean mutating) {
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (p.startsWith("/api/v1/")) {
            p = p.substring("/api/v1".length());
        }
        // Sensible Lese-Endpoints
        if (p.startsWith("/auth/keys") || p.startsWith("/auth/roles")) {
            return KEYS_MANAGE;
        }
        if (p.startsWith("/audit/log")) {
            return AUDIT_READ;
        }
        // Dateien enthalten Plugin-Configs mit API-Keys: Lesen nur mit ADMIN bzw. files.read
        if (!mutating && (p.startsWith("/files") || p.startsWith("/file/"))) {
            return FILES_READ;
        }
        if (!mutating) {
            return READ;
        }
        if (p.startsWith("/servers/") || p.contains("/rolling/restart")) {
            return SERVERS_CONTROL;
        }
        if (p.contains("/wrappers/drain")) {
            return WRAPPERS_DRAIN;
        }
        if (p.contains("/alerts/clear")) {
            return ALERTS_CLEAR;
        }
        if (p.contains("/webhook/test")) {
            return WEBHOOK_TEST;
        }
        if (p.contains("/console/send")) {
            return CONSOLE_SEND;
        }
        if (p.contains("/backups/create")) {
            return BACKUPS_CREATE;
        }
        if (p.startsWith("/backups")) {
            return BACKUPS_RESTORE;
        }
        if (p.startsWith("/recovery")) {
            return RECOVERY_MANAGE;
        }
        if (p.startsWith("/groups") || p.startsWith("/group")) {
            return GROUPS_MANAGE;
        }
        if (p.startsWith("/templates") || p.startsWith("/template")) {
            return TEMPLATES_MANAGE;
        }
        if (p.startsWith("/config")) {
            return CONFIG_WRITE;
        }
        if (p.startsWith("/files") || p.startsWith("/file")) {
            return FILES_WRITE;
        }
        if (p.startsWith("/selectors") || p.startsWith("/selector") || p.startsWith("/signs") || p.startsWith("/entity-selectors")) {
            return SELECTORS_WRITE;
        }
        if (p.startsWith("/permissions") || p.startsWith("/permission")) {
            return PERMISSIONS_MANAGE;
        }
        if (p.startsWith("/modules")) {
            return MODULES_MANAGE;
        }
        if (p.startsWith("/events")) {
            return EVENTS_WRITE;
        }
        if (p.startsWith("/proxy")) {
            return PLAYERS_WRITE;
        }
        if (p.startsWith("/players") || p.startsWith("/player") || p.startsWith("/party") || p.startsWith("/friends")
                || p.startsWith("/clans") || p.startsWith("/clan") || p.startsWith("/punishments")
                || p.startsWith("/queue") || p.startsWith("/lobby")) {
            return PLAYERS_WRITE;
        }
        return ADMIN;
    }

    /** Pruefung fuer eingebaute Rollen anhand des Mindest-Levels. */
    public static boolean builtInAllows(String role, String permission) {
        return roleLevel(role) >= minLevel(permission);
    }

    /** Pruefung fuer eigene Rollen anhand der expliziten Permission-Liste (mit Wildcards). */
    public static boolean customAllows(Collection<String> granted, String permission) {
        if (granted == null || permission == null) {
            return false;
        }
        for (String entry : granted) {
            if (entry == null) {
                continue;
            }
            String g = entry.trim().toLowerCase(Locale.ROOT);
            if (g.equals("*") || g.equals(permission)) {
                return true;
            }
            if (g.endsWith(".*") && permission.startsWith(g.substring(0, g.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    public static Set<String> knownPermissions() {
        return Set.of(READ, SERVERS_CONTROL, WRAPPERS_DRAIN, ALERTS_CLEAR, WEBHOOK_TEST, CONSOLE_SEND,
                BACKUPS_CREATE, BACKUPS_RESTORE, RECOVERY_MANAGE, GROUPS_MANAGE, TEMPLATES_MANAGE, CONFIG_WRITE,
                FILES_READ, FILES_WRITE, PLAYERS_WRITE, EVENTS_WRITE, SELECTORS_WRITE, PERMISSIONS_MANAGE, MODULES_MANAGE, AUDIT_READ,
                KEYS_MANAGE, ADMIN);
    }
}

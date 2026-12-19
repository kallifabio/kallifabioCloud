package de.kallifabio.cloud.master.security;

import java.util.List;
import java.util.Locale;

/**
 * Was die Config-API herausgeben und aendern darf. Geheimnisse (Keys, Tokens, Passwoerter, Verbindungs-URLs)
 * werden nie ausgeliefert; sicherheitsrelevante Einstellungen darf nur der OWNER setzen, sonst koennte sich ein
 * ADMIN-Key selbst zum OWNER machen oder die Wrapper-Authentifizierung abschalten.
 */
public final class ConfigAccessPolicy {

    public static final String MASKED = "********";

    private static final List<String> SECRET_PARTS = List.of("key", "token", "password", "secret", "webhookurl",
            "database.mongo.uri", "database.mysql.url", "database.mysql.user");

    private static final List<String> OWNER_ONLY_PREFIXES = List.of("cloudmaster.api.", "cloudmaster.database.",
            "cloudmaster.network.wrappertoken", "cloudmaster.network.requirewrappertoken",
            "cloudmaster.network.forwardingsecret", "cloudmaster.modules.",
            // Wer das Speicherziel aendert, bestimmt, welche Plugin-JARs in die Templates kommen.
            "cloudmaster.templatestorage.");

    private ConfigAccessPolicy() {
    }

    public static boolean isSecret(String key) {
        String k = normalize(key);
        return SECRET_PARTS.stream().anyMatch(k::contains);
    }

    public static boolean requiresOwnerToChange(String key) {
        String k = normalize(key);
        // Ein ganzer Abschnitt (z.B. "CloudMaster" oder "CloudMaster.API") darf nie von unten her ueberschrieben werden.
        return OWNER_ONLY_PREFIXES.stream().anyMatch(prefix -> k.startsWith(prefix) || prefix.startsWith(k + "."));
    }

    private static String normalize(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }
}

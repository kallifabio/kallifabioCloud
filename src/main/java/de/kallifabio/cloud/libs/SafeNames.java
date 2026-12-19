package de.kallifabio.cloud.libs;

import java.util.regex.Pattern;

/**
 * Namen von Gruppen, Servern und Template-Versionen werden zu Verzeichnisnamen. Alles, was aus einem Verzeichnis
 * ausbrechen koennte ({@code ..}, Schraegstriche, Laufwerksbuchstaben), ist hier verboten.
 */
public final class SafeNames {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private SafeNames() {
    }

    public static boolean isSafe(String name) {
        return name != null && SAFE.matcher(name).matches() && !name.equals(".") && !name.contains("..");
    }

    public static String require(String name, String what) {
        if (!isSafe(name)) {
            throw new IllegalArgumentException("Invalid " + what + ": " + name);
        }
        return name;
    }
}

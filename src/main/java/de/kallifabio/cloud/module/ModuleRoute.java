package de.kallifabio.cloud.module;

import java.util.Map;

/**
 * REST-Route eines Moduls unter {@code /api/v1/modules/<modulname>/<pfad>}. Authentifizierung und Rechte-Pruefung
 * uebernimmt der Core (lesende Requests brauchen {@code read}, schreibende {@code modules.manage}).
 * Die Rueckgabe wird als JSON serialisiert; {@link IllegalArgumentException} wird zu HTTP 400.
 */
@FunctionalInterface
public interface ModuleRoute {

    Object handle(Request request) throws Exception;

    record Request(String method, String path, Map<String, String> query, Map<String, Object> body) {
    }
}

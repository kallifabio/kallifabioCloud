package de.kallifabio.cloud.module.builtin.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Entfernter Speicher fuer Templates (S3 oder SFTP). Schluessel sind relativ zum konfigurierten Prefix/Pfad und
 * haben die Form {@code <template>/<datei>}.
 */
public interface RemoteStore extends Closeable {

    /** Namen aller Templates mit Manifest, ungeprueft so wie der Speicher sie liefert. */
    List<String> listTemplates() throws IOException;

    boolean exists(String key) throws IOException;

    /** Kleine Datei (Manifest) in den Speicher lesen; leer, wenn es sie nicht gibt. */
    Optional<byte[]> read(String key, int maxBytes) throws IOException;

    void download(String key, Path target) throws IOException;

    void upload(String key, Path source) throws IOException;

    /** Loescht die Datei; fehlt sie, passiert nichts. */
    void delete(String key) throws IOException;

    @Override
    void close();
}

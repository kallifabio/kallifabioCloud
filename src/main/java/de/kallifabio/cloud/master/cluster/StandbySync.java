package de.kallifabio.cloud.master.cluster;

import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Holt beim Standby regelmaessig den Stand des fuehrenden Masters. Authentifiziert wird mit dem Wrapper-Token,
 * der deshalb auf allen Mastern gleich sein muss. Ueber unsichere Netze nur mit TLS verwenden - das Archiv
 * enthaelt die Schluessel.
 */
final class StandbySync {

    private final ConfigManager config;
    private final ClusterManager cluster;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile String appliedHash = "";

    StandbySync(ConfigManager config, ClusterManager cluster) {
        this.config = config;
        this.cluster = cluster;
    }

    synchronized void syncQuietly() {
        String base = cluster.primaryApiUrl();
        if (base.isEmpty() || cluster.getPrimaryMasterId().equals(cluster.nodeId())) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/v1/cluster/snapshot?have=" + appliedHash))
                    .timeout(Duration.ofMinutes(5))
                    .header("X-Wrapper-Token", config.getWrapperToken())
                    .GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() == 304) {
                    return;
                }
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("HTTP " + response.statusCode()
                            + (response.statusCode() == 403 ? " - ist der WrapperToken auf allen Mastern gleich?" : ""));
                }
                new ClusterSnapshot(Path.of("")).apply(body);
                appliedHash = response.headers().firstValue("X-Snapshot-Hash").orElse("");
                config.reloadAllConfigs();
                CentralLogger.info("Cluster", "Stand vom fuehrenden Master uebernommen");
            }
        } catch (Exception e) {
            CentralLogger.warn("Cluster", "Abgleich mit " + base + " fehlgeschlagen: " + e.getMessage());
        }
    }
}

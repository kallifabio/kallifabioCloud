package de.kallifabio.cloud.pluginapi.core;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;

/**
 * Wechselt bei Multi-Master zum naechsten Master, wenn der aktuelle nicht erreichbar ist oder sich als Standby meldet.
 * Nur diese beiden Faelle werden wiederholt: dann wurde die Anfrage sicher nicht ausgefuehrt.
 */
public final class ApiFailover {

    private final List<String> bases = new ArrayList<>();
    private volatile int index;

    public ApiFailover(String primary, List<String> fallbacks) {
        add(primary);
        if (fallbacks != null) {
            fallbacks.forEach(this::add);
        }
    }

    private void add(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        String base = url.trim().replaceAll("/+$", "");
        if (!bases.contains(base)) {
            bases.add(base);
        }
    }

    public String current() {
        return bases.get(index);
    }

    private synchronized void rotate(String failed) {
        if (bases.get(index).equals(failed)) {
            index = (index + 1) % bases.size();
        }
    }

    public <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        IOException unreachable = null;
        HttpResponse<T> standby = null;
        for (int attempt = 0; attempt < bases.size(); attempt++) {
            String base = current();
            try {
                HttpResponse<T> response = client.send(rebase(request, base), handler);
                if (response.statusCode() != 503 || response.headers().firstValue("X-Cloud-Standby").isEmpty()) {
                    return response;
                }
                standby = response;
            } catch (ConnectException | HttpConnectTimeoutException e) {
                unreachable = e;
            }
            rotate(base);
        }
        if (standby != null) {
            return standby;
        }
        throw unreachable;
    }

    /** Ersetzt die bekannte Basis-URL am Anfang der Anfrage durch die gewuenschte. */
    private HttpRequest rebase(HttpRequest request, String base) {
        String url = request.uri().toString();
        for (String known : bases) {
            if (!known.equals(base) && url.startsWith(known + "/")) {
                return HttpRequest.newBuilder(request, (name, value) -> true)
                        .uri(URI.create(base + url.substring(known.length()))).build();
            }
        }
        return request;
    }
}

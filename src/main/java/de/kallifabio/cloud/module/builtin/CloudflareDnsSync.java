package de.kallifabio.cloud.module.builtin;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Gleicht A-, AAAA- und SRV-Records bei Cloudflare mit den gewuenschten Proxys ab. Netzwerk-Teil der
 * {@link CloudflareDnsModule}, getrennt, damit er gegen einen Stub-Server getestet werden kann
 * (die Basis-URL ist konfigurierbar).
 */
final class CloudflareDnsSync {

    record Desired(Set<String> ipv4, Set<String> ipv6, Set<Integer> srvPorts, boolean srvEnabled) {
    }

    record Result(int created, int deleted) {
        boolean changed() {
            return created > 0 || deleted > 0;
        }
    }

    private final Gson gson = new Gson();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String apiBase;
    private final String token;
    private final String zone;
    private final String name;
    private final int ttl;

    CloudflareDnsSync(String apiBase, String token, String zone, String name, int ttl) {
        this.apiBase = apiBase.replaceAll("/+$", "");
        this.token = token;
        this.zone = zone;
        this.name = name;
        this.ttl = Math.max(60, ttl);
    }

    String srvName() {
        return "_minecraft._tcp." + name;
    }

    Result sync(Desired desired) throws Exception {
        int created = 0;
        int deleted = 0;
        Result a = syncType("A", name, desired.ipv4());
        Result aaaa = syncType("AAAA", name, desired.ipv6());
        created += a.created() + aaaa.created();
        deleted += a.deleted() + aaaa.deleted();

        // SRV nur verwalten, wenn aktiviert - sonst bleiben auch eigene SRV-Records unangetastet.
        if (desired.srvEnabled()) {
            Set<String> ports = new TreeSet<>();
            desired.srvPorts().forEach(p -> ports.add(String.valueOf(p)));
            Result srv = syncType("SRV", srvName(), ports);
            created += srv.created();
            deleted += srv.deleted();
        }
        return new Result(created, deleted);
    }

    private Result syncType(String type, String recordName, Set<String> desiredKeys) throws Exception {
        List<CloudflareDnsPlanner.Existing> existing = list(type, recordName);
        boolean hasManaged = existing.stream().anyMatch(CloudflareDnsPlanner.Existing::managed);
        if (desiredKeys.isEmpty() && !hasManaged) {
            return new Result(0, 0);
        }
        CloudflareDnsPlanner.Plan plan = CloudflareDnsPlanner.plan(desiredKeys, existing);
        for (String key : plan.toCreate()) {
            create(type, recordName, key);
        }
        for (CloudflareDnsPlanner.Existing record : plan.toDelete()) {
            call("DELETE", "/zones/" + zone + "/dns_records/" + record.id(), null);
        }
        return new Result(plan.toCreate().size(), plan.toDelete().size());
    }

    private List<CloudflareDnsPlanner.Existing> list(String type, String recordName) throws Exception {
        JsonObject response = call("GET", "/zones/" + zone + "/dns_records?type=" + type + "&per_page=100&name="
                + URLEncoder.encode(recordName, StandardCharsets.UTF_8), null);
        List<CloudflareDnsPlanner.Existing> records = new ArrayList<>();
        JsonArray result = response.getAsJsonArray("result");
        if (result == null) {
            return records;
        }
        for (JsonElement element : result) {
            JsonObject record = element.getAsJsonObject();
            // Bei SRV ist der Vergleichsschluessel der Port, sonst die IP.
            String key = "SRV".equals(type) && record.has("data") && record.get("data").isJsonObject()
                    && record.getAsJsonObject("data").has("port")
                    ? record.getAsJsonObject("data").get("port").getAsString()
                    : record.get("content").getAsString();
            String comment = record.has("comment") && !record.get("comment").isJsonNull() ? record.get("comment").getAsString() : "";
            records.add(new CloudflareDnsPlanner.Existing(record.get("id").getAsString(), key, comment));
        }
        return records;
    }

    private void create(String type, String recordName, String key) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("type", type);
        body.addProperty("name", recordName);
        body.addProperty("ttl", ttl);
        body.addProperty("comment", CloudflareDnsPlanner.MANAGED_MARKER);
        if ("SRV".equals(type)) {
            JsonObject data = new JsonObject();
            data.addProperty("service", "_minecraft");
            data.addProperty("proto", "_tcp");
            data.addProperty("name", name);
            data.addProperty("priority", 0);
            data.addProperty("weight", 5);
            data.addProperty("port", Integer.parseInt(key));
            data.addProperty("target", name);
            body.add("data", data);
        } else {
            body.addProperty("content", key);
            body.addProperty("proxied", false); // Minecraft-TCP laeuft nicht durch den Cloudflare-HTTP-Proxy
        }
        call("POST", "/zones/" + zone + "/dns_records", gson.toJson(body));
    }

    private JsonObject call(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(apiBase + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonObject json = JsonParser.parseString(response.body().isBlank() ? "{}" : response.body()).getAsJsonObject();
        if (response.statusCode() / 100 != 2 || (json.has("success") && !json.get("success").getAsBoolean())) {
            // Weder Token noch Request-Header tauchen in der Meldung auf.
            String detail = json.has("errors") ? json.get("errors").toString() : "HTTP " + response.statusCode();
            throw new IllegalStateException("Cloudflare " + method + " " + path.replaceAll("\\?.*", "") + " -> " + detail);
        }
        return json;
    }
}

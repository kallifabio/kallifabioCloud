package de.kallifabio.cloud.module.builtin.storage;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Kleiner S3-Ersatz (Path-Style), der jede Signatur und den Body-Hash aus der empfangenen Anfrage nachrechnet. */
final class FakeS3 implements AutoCloseable {

    static final String ACCESS = "test-access";
    static final String SECRET = "test-secret";
    static final String BUCKET = "cloud";
    private static final Pattern AUTH = Pattern.compile(
            "AWS4-HMAC-SHA256 Credential=([^/]+)/(\\d{8})/([^/]+)/s3/aws4_request,SignedHeaders=([^,]+),Signature=(\\w+)");

    final TreeMap<String, byte[]> objects = new TreeMap<>();
    final List<String> requests = new ArrayList<>();
    private final HttpServer server;
    int pageSize = 1000;

    FakeS3() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    StorageSettings.S3 settings(String secret, String prefix) {
        String host = server.getAddress().getAddress().getHostAddress();
        String endpoint = "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + server.getAddress().getPort();
        return new StorageSettings.S3(endpoint, "eu-test-1", BUCKET, prefix, ACCESS, secret, true);
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String method = exchange.getRequestMethod();
            URI uri = exchange.getRequestURI();
            requests.add(method + " " + uri.getRawPath());
            if (!signatureValid(exchange, body)) {
                reply(exchange, 403, "<Error><Code>SignatureDoesNotMatch</Code></Error>");
                return;
            }
            String path = URLDecoder.decode(uri.getRawPath(), StandardCharsets.UTF_8);
            if (path.equals("/" + BUCKET) && method.equals("GET")) {
                list(exchange, uri.getRawQuery());
                return;
            }
            if (!path.startsWith("/" + BUCKET + "/")) {
                reply(exchange, 404, "<Error><Code>NoSuchBucket</Code></Error>");
                return;
            }
            String key = path.substring(BUCKET.length() + 2);
            switch (method) {
                case "PUT" -> {
                    objects.put(key, body);
                    exchange.sendResponseHeaders(200, -1);
                }
                case "GET", "HEAD" -> {
                    byte[] data = objects.get(key);
                    if (data == null) {
                        if (method.equals("HEAD")) {
                            exchange.sendResponseHeaders(404, -1);
                        } else {
                            reply(exchange, 404, "<Error><Code>NoSuchKey</Code></Error>");
                        }
                    } else if (method.equals("HEAD") || data.length == 0) {
                        exchange.sendResponseHeaders(200, -1);
                    } else {
                        exchange.sendResponseHeaders(200, data.length);
                        exchange.getResponseBody().write(data);
                    }
                }
                case "DELETE" -> {
                    objects.remove(key);
                    exchange.sendResponseHeaders(204, -1);
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
        }
    }

    private boolean signatureValid(HttpExchange exchange, byte[] body) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        Matcher auth = AUTH.matcher(authorization == null ? "" : authorization);
        if (!auth.matches() || !auth.group(1).equals(ACCESS)) {
            return false;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : auth.group(4).split(";")) {
            headers.put(name, exchange.getRequestHeaders().getFirst(name));
        }
        String payloadHash = headers.get("x-amz-content-sha256");
        if (!S3Signer.sha256Hex(body).equals(payloadHash)) {
            return false;
        }
        LocalDateTime time = LocalDateTime.parse(headers.get("x-amz-date"),
                DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        URI uri = URI.create("http://" + headers.get("host") + exchange.getRequestURI().toString());
        String expected = S3Signer.sign(exchange.getRequestMethod(), uri, headers, payloadHash,
                time.toInstant(ZoneOffset.UTC), auth.group(3), ACCESS, SECRET).get("authorization");
        return expected.equals(authorization);
    }

    private void list(HttpExchange exchange, String rawQuery) throws IOException {
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            query.put(parts[0], URLDecoder.decode(parts.length < 2 ? "" : parts[1], StandardCharsets.UTF_8));
        }
        List<String> keys = objects.keySet().stream()
                .filter(key -> key.startsWith(query.getOrDefault("prefix", ""))).toList();
        int start = Integer.parseInt(query.getOrDefault("continuation-token", "page=0").substring("page=".length()));
        int end = Math.min(keys.size(), start + pageSize);
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?><ListBucketResult>");
        keys.subList(start, end).forEach(key -> xml.append("<Contents><Key>").append(key).append("</Key></Contents>"));
        if (end < keys.size()) {
            // "=" im Token prueft, dass der Client es kodiert zurueckschickt.
            xml.append("<NextContinuationToken>page=").append(end).append("</NextContinuationToken>");
        }
        reply(exchange, 200, xml.append("</ListBucketResult>").toString());
    }

    private static void reply(HttpExchange exchange, int status, String xml) throws IOException {
        byte[] data = xml.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

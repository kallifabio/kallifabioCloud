package de.kallifabio.cloud.module.builtin.storage;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** S3-kompatibler Objektspeicher ueber {@code java.net.http} mit eigener SigV4-Signatur. */
final class S3Store implements RemoteStore {

    private static final Duration SMALL = Duration.ofSeconds(60);
    private static final Duration TRANSFER = Duration.ofMinutes(30);
    private static final String EMPTY_HASH = S3Signer.sha256Hex(new byte[0]);
    private static final Pattern ERROR_CODE = Pattern.compile("<Code>([A-Za-z0-9]{1,64})</Code>");
    private static final Pattern KEY = Pattern.compile("<Key>([^<]*)</Key>");
    private static final Pattern NEXT_TOKEN = Pattern.compile("<NextContinuationToken>([^<]*)</NextContinuationToken>");

    private final StorageSettings.S3 settings;
    private final String authority;
    private final String bucketUrl;
    private final String prefix;
    private final HttpClient http;

    S3Store(StorageSettings.S3 settings) throws IOException {
        this.settings = settings;
        String endpoint = settings.endpoint().isEmpty()
                ? "https://s3." + settings.region() + ".amazonaws.com" : settings.endpoint().replaceAll("/+$", "");
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IOException("S3.Endpoint is not a valid URL");
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        if ((!https && !"http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null) {
            throw new IOException("S3.Endpoint must look like https://host[:port]");
        }
        if (!settings.bucket().matches("[A-Za-z0-9][A-Za-z0-9._-]{1,254}")) {
            throw new IOException("S3.Bucket is not a valid bucket name");
        }
        // Standard-Port weglassen, damit der signierte Host genau dem gesendeten Host-Header entspricht.
        int port = uri.getPort() == (https ? 443 : 80) ? -1 : uri.getPort();
        String host = settings.pathStyle() ? uri.getHost() : settings.bucket() + "." + uri.getHost();
        this.authority = port < 0 ? host : host + ":" + port;
        String base = (https ? "https://" : "http://") + authority + uri.getRawPath();
        this.bucketUrl = settings.pathStyle() ? base + "/" + settings.bucket() : base;

        String trimmed = settings.prefix().replaceAll("^/+|/+$", "");
        for (String segment : trimmed.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IOException("S3.Prefix must not contain . or ..");
            }
        }
        this.prefix = trimmed.isEmpty() ? "" : trimmed + "/";
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER) // die Signatur gilt nur fuer diesen Host
                .build();
    }

    private URI objectUri(String key) {
        return URI.create(bucketUrl + "/" + S3Signer.encode(prefix + key, true));
    }

    private <T> HttpResponse<T> send(String method, URI uri, String payloadHash, HttpRequest.BodyPublisher body,
                                     HttpResponse.BodyHandler<T> handler, Duration timeout) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("host", authority);
        Map<String, String> signed = S3Signer.sign(method, uri, headers, payloadHash, Instant.now(), settings.region(),
                settings.accessKey(), settings.secretKey());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).method(method, body);
        signed.forEach((name, value) -> {
            if (!name.equals("host")) { // setzt der HttpClient selbst
                request.header(name, value);
            }
        });
        CompletableFuture<HttpResponse<T>> future = http.sendAsync(request.build(), handler);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("S3 request interrupted");
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IOException("S3 request timed out");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new IOException("S3 request failed: " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : " " + cause.getMessage()), cause);
        }
    }

    private static IOException failure(String what, int status, byte[] body) {
        Matcher code = ERROR_CODE.matcher(body == null ? "" : new String(body, StandardCharsets.UTF_8));
        return new IOException("S3 " + what + " failed: HTTP " + status + (code.find() ? " " + code.group(1) : ""));
    }

    @Override
    public List<String> listTemplates() throws IOException {
        List<String> names = new ArrayList<>();
        String token = null;
        do {
            String query = "list-type=2&prefix=" + S3Signer.encode(prefix, false)
                    + (token == null ? "" : "&continuation-token=" + S3Signer.encode(token, false));
            HttpResponse<byte[]> response = send("GET", URI.create(bucketUrl + "?" + query), EMPTY_HASH,
                    HttpRequest.BodyPublishers.noBody(), HttpResponse.BodyHandlers.ofByteArray(), SMALL);
            if (response.statusCode() != 200) {
                throw failure("list", response.statusCode(), response.body());
            }
            String xml = new String(response.body(), StandardCharsets.UTF_8);
            Matcher keys = KEY.matcher(xml);
            while (keys.find()) {
                String key = unescape(keys.group(1));
                if (key.startsWith(prefix) && key.endsWith("/manifest.json")) {
                    String name = key.substring(prefix.length(), key.length() - "/manifest.json".length());
                    if (!name.contains("/")) {
                        names.add(name);
                    }
                }
            }
            Matcher next = NEXT_TOKEN.matcher(xml);
            token = next.find() ? unescape(next.group(1)) : null;
        } while (token != null);
        return names;
    }

    private static String unescape(String value) {
        return value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    @Override
    public boolean exists(String key) throws IOException {
        HttpResponse<Void> response = send("HEAD", objectUri(key), EMPTY_HASH, HttpRequest.BodyPublishers.noBody(),
                HttpResponse.BodyHandlers.discarding(), SMALL);
        if (response.statusCode() == 200) {
            return true;
        }
        if (response.statusCode() == 404) {
            return false;
        }
        throw failure("head " + key, response.statusCode(), null);
    }

    @Override
    public Optional<byte[]> read(String key, int maxBytes) throws IOException {
        HttpResponse<byte[]> response = send("GET", objectUri(key), EMPTY_HASH, HttpRequest.BodyPublishers.noBody(),
                HttpResponse.BodyHandlers.ofByteArray(), SMALL);
        if (response.statusCode() == 404) {
            Matcher code = ERROR_CODE.matcher(new String(response.body(), StandardCharsets.UTF_8));
            if (code.find() && code.group(1).equals("NoSuchBucket")) {
                throw failure("get " + key, 404, response.body());
            }
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw failure("get " + key, response.statusCode(), response.body());
        }
        if (response.body().length > maxBytes) {
            throw new IOException("S3 object " + key + " is too large");
        }
        return Optional.of(response.body());
    }

    @Override
    public void download(String key, Path target) throws IOException {
        HttpResponse<Path> response = send("GET", objectUri(key), EMPTY_HASH, HttpRequest.BodyPublishers.noBody(),
                HttpResponse.BodyHandlers.ofFile(target), TRANSFER);
        if (response.statusCode() != 200) {
            Files.deleteIfExists(target);
            throw failure("get " + key, response.statusCode(), null);
        }
    }

    @Override
    public void upload(String key, Path source) throws IOException {
        HttpResponse<byte[]> response = send("PUT", objectUri(key), TemplateArchive.sha256(source),
                HttpRequest.BodyPublishers.ofFile(source), HttpResponse.BodyHandlers.ofByteArray(), TRANSFER);
        if (response.statusCode() != 200) {
            throw failure("put " + key, response.statusCode(), response.body());
        }
    }

    @Override
    public void delete(String key) throws IOException {
        HttpResponse<byte[]> response = send("DELETE", objectUri(key), EMPTY_HASH, HttpRequest.BodyPublishers.noBody(),
                HttpResponse.BodyHandlers.ofByteArray(), SMALL);
        int status = response.statusCode();
        if (status != 200 && status != 204 && status != 404) {
            throw failure("delete " + key, status, response.body());
        }
    }

    @Override
    public void close() {
        http.close();
    }
}

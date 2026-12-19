package de.kallifabio.cloud.api;

import com.google.gson.Gson;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.DefaultSSLWebSocketServerFactory;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;

public class LiveWebSocketServer extends WebSocketServer {

    private final Gson gson = new Gson();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(daemonThreadFactory());
    private Supplier<Map<String, Object>> snapshotSupplier;
    private Predicate<String> apiKeyValidator;
    private Predicate<String> headerKeyValidator;
    private java.util.function.BooleanSupplier accepting = () -> true;

    public LiveWebSocketServer(int port) {
        super(new InetSocketAddress(port));
    }

    public void setSnapshotSupplier(Supplier<Map<String, Object>> snapshotSupplier) {
        this.snapshotSupplier = snapshotSupplier;
    }

    public void setApiKeyValidator(Predicate<String> apiKeyValidator) {
        this.apiKeyValidator = apiKeyValidator;
    }

    /** Akzeptiert echte API-Keys, aber nur im X-API-Key-Header (nie in der URL). */
    public void setHeaderKeyValidator(Predicate<String> headerKeyValidator) {
        this.headerKeyValidator = headerKeyValidator;
    }

    /** Multi-Master: ein Standby nimmt keine Verbindungen an - dort kaeme nie ein Ereignis an. */
    public void setAccepting(java.util.function.BooleanSupplier accepting) {
        this.accepting = accepting;
    }

    public void disconnectAll(String reason) {
        for (WebSocket connection : getConnections()) {
            connection.close(1012, reason);
        }
    }

    public void configureTls(SSLContext sslContext) {
        if (sslContext != null) {
            setWebSocketFactory(new DefaultSSLWebSocketServerFactory(sslContext));
        }
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        if (!accepting.getAsBoolean()) {
            conn.close(1013, "standby");
            return;
        }
        if (!isAuthorized(handshake)) {
            conn.close(1008, "Unauthorized");
            return;
        }
        conn.send("{\"type\":\"welcome\",\"message\":\"Live stream connected\"}");
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        if ("ping".equalsIgnoreCase(message)) {
            conn.send("pong");
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
    }

    @Override
    public void onStart() {
        scheduler.scheduleAtFixedRate(this::broadcastSnapshot, 1, 5, TimeUnit.SECONDS);
    }

    private void broadcastSnapshot() {
        try {
            if (snapshotSupplier == null || getConnections().isEmpty()) {
                return;
            }
            Map<String, Object> snapshot = snapshotSupplier.get();
            if (snapshot == null) {
                snapshot = new HashMap<>();
                snapshot.put("type", "live_update");
                snapshot.put("state", "EMPTY");
            }
            String payload = gson.toJson(snapshot);
            broadcast(payload);
        } catch (Exception ex) {
            Map<String, Object> error = new HashMap<>();
            error.put("type", "live_error");
            error.put("message", ex.getMessage() == null ? "Snapshot failed" : ex.getMessage());
            try {
                if (!getConnections().isEmpty()) {
                    broadcast(gson.toJson(error));
                }
            } catch (Exception ignored) {
                // Keep the scheduler alive even if clients disconnect while sending the error snapshot.
            }
        }
    }

    public void shutdown() {
        scheduler.shutdownNow();
        try {
            stop(1000);
        } catch (Exception ignored) {
        }
    }

    private boolean isAuthorized(ClientHandshake handshake) {
        if (apiKeyValidator == null) {
            return true;
        }

        String headerKey = handshake.getFieldValue("X-API-Key");
        if (headerKey != null && !headerKey.isBlank()) {
            String trimmed = headerKey.trim();
            return apiKeyValidator.test(trimmed) || (headerKeyValidator != null && headerKeyValidator.test(trimmed));
        }

        String token = extractTokenFromPath(handshake.getResourceDescriptor());
        return token != null && apiKeyValidator.test(token);
    }

    private String extractTokenFromPath(String descriptor) {
        if (descriptor == null || !descriptor.contains("?")) {
            return null;
        }
        String query = descriptor.substring(descriptor.indexOf('?') + 1);
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length != 2) {
                continue;
            }
            if ("token".equalsIgnoreCase(parts[0])) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static ThreadFactory daemonThreadFactory() {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "KalliCloud-LiveWS-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}

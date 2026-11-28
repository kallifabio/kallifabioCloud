/**
 * Erstellt von Gamer_Kidd_LP | kallifabio
 * am 03.10.2024 um 18:21
 * Projektname: CloudSystemTest
 * Packagename: de.kallifabio.cloudsystem
 */

package de.kallifabio.cloud.wrapper;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryonet.Client;
import com.esotericsoftware.kryonet.Connection;
import com.esotericsoftware.kryonet.Listener;
import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.console.ConsoleColors;
import de.kallifabio.cloud.libs.Message;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.Master;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.reflect.Method;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public class Wrapper {

    private Client client;
    private String wrapperId;
    private String hostname;
    private String routeHost;
    private int maxMemory;
    private int availableMemory;

    // Server Management
    private final Map<String, Serverprocess> managedServers = new ConcurrentHashMap<>();
    private final Set<String> restartInProgress = ConcurrentHashMap.newKeySet();
    private final Set<String> startInProgress = ConcurrentHashMap.newKeySet();
    private final Set<String> stopInProgress = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> restartRetryCounts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(3);

    // Connection State
    private volatile boolean connected = false;
    private volatile boolean reconnecting = false;
    private volatile boolean shuttingDown = false; // NEU: Shutdown-Flag
    private int reconnectAttempts = 0;
    private static final int MAX_RECONNECT_ATTEMPTS = 10;
    private static final long RECONNECT_DELAY_MS = 5000;

    // Heartbeat
    private ScheduledFuture<?> heartbeatTask;
    private static final long HEARTBEAT_INTERVAL_MS = 5000;
    private static final int START_RETRY_LIMIT = 8;

    // Metrics
    private final OperatingSystemMXBean osBean;

    public Wrapper() {
        this.wrapperId = generateWrapperId();
        this.hostname = detectHostname();
        this.routeHost = detectRouteHost();
        this.osBean = ManagementFactory.getOperatingSystemMXBean();
        this.maxMemory = detectUsableWrapperMemoryMb();
        this.availableMemory = calculateAvailableMemory();

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Wrapper-ID: " + wrapperId + " | routeHost: " + routeHost + " | usable RAM: " + maxMemory + "MB");
    }

    public void start() {
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Initialisiere Wrapper...");

        // Initialize client
        client = new Client(32768, 8192);
        registerKryoClasses(client.getKryo());

        // Setup network listener
        setupNetworkListener();

        // Start client in separate thread (WICHTIG!)
        new Thread(client, "KryoNet-Client").start();

        // Wait a bit for client to be ready
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Connect to master
        connectToMaster();

        // Start background tasks
        startBackgroundTasks();

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Wrapper initialisiert");
    }

    private void registerKryoClasses(Kryo kryo) {
        kryo.setReferences(false);
        kryo.setRegistrationRequired(false);

        // Basis-Klassen
        kryo.register(HashMap.class);
        kryo.register(ArrayList.class);
        kryo.register(String[].class);

        // Server Status & Listen
        kryo.register(Message.ServerStatusMessage.class);
        kryo.register(Message.ServerListRequest.class);
        kryo.register(Message.ServerListResponse.class);
        kryo.register(Message.ServerInfo.class);

        // Server Commands & Heartbeat
        kryo.register(Message.ServerCommand.class);
        kryo.register(Message.PluginHeartbeat.class);

        // Wrapper Management
        kryo.register(Message.WrapperRegister.class);
        kryo.register(Message.WrapperRegisterAck.class);
        kryo.register(Message.WrapperHeartbeat.class);
        kryo.register(Message.WrapperCommand.class);
        kryo.register(Message.Ping.class);
        kryo.register(Message.Pong.class);

        // Server Metrics
        kryo.register(Message.ServerMetrics.class);
        kryo.register(Message.ServerLoadUpdate.class);

        // Player Management
        kryo.register(Message.PlayerJoinRequest.class);
        kryo.register(Message.PlayerJoinResponse.class);
        kryo.register(Message.PlayerConnectRequest.class);
        kryo.register(Message.PlayerConnectResponse.class);
        kryo.register(Message.PlayerTransfer.class);

        // Queue Management
        kryo.register(Message.QueueUpdate.class);
        kryo.register(Message.QueueKeepAlive.class);
        kryo.register(Message.ServerLog.class);
        kryo.register(Message.PermissionSync.class);
        kryo.register(Message.PlayerNotification.class);

        // Cluster Management
        kryo.register(Message.ClusterSync.class);
        kryo.register(Message.ClusterHeartbeat.class);
        kryo.register(Message.MasterElection.class);

        // Auto-Scaling
        kryo.register(Message.ScalingDecision.class);
        kryo.register(Message.ResourceRequest.class);

        // Monitoring
        kryo.register(Message.HealthCheck.class);
        kryo.register(Message.Alert.class);

        // Template Sync
        kryo.register(Message.TemplateSyncRequest.class);
        kryo.register(Message.TemplateSyncResponse.class);

        // Configuration
        kryo.register(Message.ConfigUpdate.class);

        // Backup & Recovery
        kryo.register(Message.BackupRequest.class);
        kryo.register(Message.RestoreRequest.class);

        // Performance
        kryo.register(Message.PerformanceProfile.class);

        // Cross-Master
        kryo.register(Message.CrossMasterRequest.class);
        kryo.register(Message.CrossMasterResponse.class);

        // Database
        kryo.register(Message.DatabaseSync.class);

        // API
        kryo.register(Message.APIRequest.class);
        kryo.register(Message.APIResponse.class);

        // Arrays fuer byte[]
        kryo.register(Message.WrapperTask.class);
        kryo.register(Message.WrapperTaskResult.class);
        kryo.register(byte[].class);

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Kryo-Klassen registriert");
    }

    private void setupNetworkListener() {
        client.addListener(new Listener() {
            @Override
            public void connected(Connection connection) {
                handleConnected(connection);
            }

            @Override
            public void disconnected(Connection connection) {
                handleDisconnected(connection);
            }

            @Override
            public void received(Connection connection, Object object) {
                handleMessage(connection, object);
            }

            public void exceptionCaught(Connection connection, Throwable cause) {
                if (!(cause instanceof IOException)) {
                    ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                            " Wrapper-Fehler: " + cause.getMessage());
                }
            }
        });
    }

    private void connectToMaster() {
        String masterHost;
        int tcpPort;
        int udpPort;
        ConfigManager cfg = new ConfigManager();

        // Combined-Mode: bevorzuge konfigurierten ConnectHost statt hartem Localhost.
        if (Master.getInstance() != null) {
            String configured = Master.getInstance().getConfigManager().getMasterConnectHost();
            masterHost = (configured == null || configured.isBlank()) ? "127.0.0.1" : configured.trim();
            tcpPort = Master.getInstance().getMasterPort();
            udpPort = Master.getInstance().getMasterUdpPort();
        } else {
            masterHost = cfg.getMasterConnectHost();
            tcpPort = cfg.getMasterTcpPort();
            udpPort = cfg.getMasterUdpPort();
        }

        try {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Verbinde zu Master: " + masterHost + ":" + tcpPort);

            client.connect(10000, masterHost, tcpPort, udpPort);

        } catch (IOException e) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Verbindung zu Master fehlgeschlagen: " + e.getMessage());
            e.printStackTrace(); // Zeige vollstaendigen Stacktrace fuer Debugging

            // Schedule reconnect
            scheduleReconnect();
        }
    }

    private void handleConnected(Connection connection) {
        connected = true;
        reconnectAttempts = 0;

        ConsoleScreenManager.printToTerminal(ConsoleColors.GREEN + ConsoleColors.PREFIX +
                ConsoleColors.getCurrentTime() + " [OK] Mit Master verbunden");

        // Send registration
        registerWithMaster();

        // Start heartbeat
        startHeartbeat();
        syncManagedServersAfterReconnect();
    }

    private void handleDisconnected(Connection connection) {
        if (connected) {
            connected = false;

            // NEU: Nur Reconnect wenn nicht am Herunterfahren
            if (!shuttingDown) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " Verbindung zu Master verloren");

                // Stop heartbeat
                stopHeartbeat();

                // Warte 1 Sekunde vor Reconnect
                scheduler.schedule(() -> {
                    if (!reconnecting && !shuttingDown) {
                        scheduleReconnect();
                    }
                }, 1000, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void registerWithMaster() {
        Message.WrapperRegister register = new Message.WrapperRegister();
        register.wrapperId = wrapperId;
        register.hostname = hostname;
        register.routeHost = routeHost;
        register.maxMemory = maxMemory;
        register.availableMemory = calculateAvailableMemory();
        register.version = "1.0.2";
        register.token = new ConfigManager().getWrapperToken();

        client.sendTCP(register);

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Registrierung gesendet");
    }

    private void handleMessage(Connection connection, Object object) {
        if (object instanceof Message.WrapperRegisterAck) {
            handleRegisterAck((Message.WrapperRegisterAck) object);
        } else if (object instanceof Message.ServerCommand) {
            handleServerCommand((Message.ServerCommand) object);
        } else if (object instanceof Message.Ping) {
            handlePing((Message.Ping) object);
        } else if (object instanceof Message.ConfigUpdate) {
            reloadLocalConfig((Message.ConfigUpdate) object);
        } else if (object instanceof Message.PlayerTransfer) {
            handlePlayerTransfer((Message.PlayerTransfer) object);
        } else if (object instanceof Message.PermissionSync) {
            handlePermissionSync((Message.PermissionSync) object);
        } else if (object instanceof Message.WrapperTask) {
            handleWrapperTask((Message.WrapperTask) object);
        }
    }

    private void handlePing(Message.Ping ping) {
        Message.Pong pong = new Message.Pong();
        pong.sourceId = wrapperId;
        pong.pingTimestamp = ping.timestamp;
        pong.timestamp = System.currentTimeMillis();
        client.sendTCP(pong);
    }

    private void handleRegisterAck(Message.WrapperRegisterAck ack) {
        if (ack.success) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.GREEN + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " [OK] Registrierung bestaetigt von Master: " + ack.masterId);
        } else {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Registrierung abgelehnt - stimmt CloudMaster.Network.WrapperToken "
                    + "in der Wrapper-Config mit dem Token des Masters ueberein?");
        }
    }

    /**
     * Welt-Backup/-Restore im Auftrag des Masters. Laeuft in einem eigenen Thread, weil Welten gross sind und der
     * Netzwerk-Thread nicht blockieren darf. Das Archiv wandert ueber die Wrapper-API des Masters (Wrapper-Token).
     */
    private void handleWrapperTask(Message.WrapperTask task) {
        Thread worker = new Thread(() -> {
            try {
                ConfigManager cfg = new ConfigManager();
                if ("BACKUP_WORLDS".equals(task.type)) {
                    runWorldBackup(cfg, task);
                } else if ("RESTORE_WORLDS".equals(task.type)) {
                    runWorldRestore(cfg, task);
                } else {
                    reportTaskResult(task, false, "Unknown task type " + task.type);
                }
            } catch (Exception e) {
                CentralLogger.warn("Wrapper/" + wrapperId, "Auftrag " + task.taskId + " fehlgeschlagen: " + e.getMessage());
                reportTaskResult(task, false, String.valueOf(e.getMessage()));
            }
        }, "wrapper-task-" + task.taskId);
        worker.setDaemon(true);
        worker.start();
    }

    private void runWorldBackup(ConfigManager cfg, Message.WrapperTask task) throws Exception {
        java.nio.file.Path serverDir = java.nio.file.Path.of("servers", safeSegment(task.group), safeSegment(task.server));
        if (!java.nio.file.Files.isDirectory(serverDir)) {
            reportTaskResult(task, false, "Server directory not found on wrapper " + wrapperId + ": " + serverDir);
            return;
        }
        java.nio.file.Path zip = java.nio.file.Files.createTempFile("world-backup-" + task.server + "-", ".zip");
        try {
            try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(zip)) {
                de.kallifabio.cloud.master.backup.WorldArchive.writeWorldsBackup(serverDir, task.group, task.server, out);
            }
            java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient().send(
                    TemplateSyncClient.request(cfg, TemplateSyncClient.baseUrl(cfg)
                                    + "/api/v1/wrapper/backups/upload?task=" + java.net.URLEncoder.encode(task.taskId, java.nio.charset.StandardCharsets.UTF_8))
                            .header("Content-Type", "application/zip")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofFile(zip)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                reportTaskResult(task, false, "Upload rejected by master: HTTP " + response.statusCode());
            }
            // Bei Erfolg schliesst der Master den Auftrag selbst ab, sobald das Archiv gespeichert ist.
        } finally {
            java.nio.file.Files.deleteIfExists(zip);
        }
    }

    private void runWorldRestore(ConfigManager cfg, Message.WrapperTask task) throws Exception {
        java.nio.file.Path zip = java.nio.file.Files.createTempFile("world-restore-" + task.server + "-", ".zip");
        try {
            java.net.http.HttpResponse<java.nio.file.Path> response = java.net.http.HttpClient.newHttpClient().send(
                    TemplateSyncClient.request(cfg, TemplateSyncClient.baseUrl(cfg) + "/api/v1/wrapper/backups/download?task="
                                    + java.net.URLEncoder.encode(task.taskId, java.nio.charset.StandardCharsets.UTF_8) + "&name="
                                    + java.net.URLEncoder.encode(task.backupName, java.nio.charset.StandardCharsets.UTF_8))
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofFile(zip, java.nio.file.StandardOpenOption.WRITE,
                            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING));
            if (response.statusCode() / 100 != 2) {
                reportTaskResult(task, false, "Download rejected by master: HTTP " + response.statusCode());
                return;
            }
            java.util.List<String> restored = de.kallifabio.cloud.master.backup.WorldArchive.restoreWorlds(
                    zip, java.nio.file.Path.of("servers"), java.nio.file.Path.of("restore_safety"),
                    java.nio.file.Path.of("restore_staging"), name -> managedServers.containsKey(name));
            reportTaskResult(task, true, "restored " + restored);
        } catch (IllegalStateException e) {
            reportTaskResult(task, false, e.getMessage());
        } finally {
            java.nio.file.Files.deleteIfExists(zip);
        }
    }

    private static String safeSegment(String value) {
        if (value == null || value.isBlank() || value.contains("..") || value.contains("/") || value.contains("\\")) {
            throw new IllegalArgumentException("Invalid path segment: " + value);
        }
        return value;
    }

    private void reportTaskResult(Message.WrapperTask task, boolean success, String message) {
        if (!connected) {
            return;
        }
        Message.WrapperTaskResult result = new Message.WrapperTaskResult();
        result.taskId = task.taskId;
        result.success = success;
        result.message = message;
        client.sendTCP(result);
    }

    private void handleServerCommand(Message.ServerCommand command) {
        switch (command.command.toUpperCase()) {
            case "START" -> startServer(command.serverName, command.groupName, command.port);
            case "STOP", "GRACEFUL_STOP" -> stopServer(command.serverName, true);
            case "FORCE_STOP" -> stopServer(command.serverName, false);
            case "RESTART" -> restartServer(command.serverName);
            case "REGISTER_BACKEND_ROUTE" -> registerBackendRoute(command.serverName, command.targetHost, command.port);
            case "UNREGISTER_BACKEND_ROUTE" -> unregisterBackendRoute(command.serverName);
            default -> ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Unbekannter Befehl: " + command.command);
        }
    }

    private void registerBackendRoute(String backendServerName, String targetHost, int targetPort) {
        if (backendServerName == null || backendServerName.isBlank() || targetPort <= 0) {
            return;
        }
        for (Serverprocess process : managedServers.values()) {
            if (process == null || !isProxyGroup(process.getGroupName())) {
                continue;
            }
            process.registerBackendRouteInProxyConfig(backendServerName, targetHost, targetPort);
        }
    }

    private void unregisterBackendRoute(String backendServerName) {
        if (backendServerName == null || backendServerName.isBlank()) {
            return;
        }
        for (Serverprocess process : managedServers.values()) {
            if (process == null || !isProxyGroup(process.getGroupName())) {
                continue;
            }
            process.unregisterBackendRouteInProxyConfig(backendServerName);
        }
    }

    private void handlePlayerTransfer(Message.PlayerTransfer transfer) {
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Spieler-Transfer: " + transfer.playerUuid + " von " + transfer.fromServer +
                " zu " + transfer.toServer);

        // Forward to appropriate server
        Serverprocess server = managedServers.get(transfer.toServer);
        if (server != null) {
            server.sendCommand("transfer " + transfer.playerUuid);
        }
    }

    private void handlePermissionSync(Message.PermissionSync sync) {
        if (sync == null || sync.playerUuid == null || sync.playerUuid.isBlank()) {
            return;
        }
        for (Serverprocess server : managedServers.values()) {
            if (sync.targetServer != null && !sync.targetServer.isBlank()
                    && !sync.targetServer.equalsIgnoreCase(server.getServerName())) {
                continue;
            }
            server.applyPermissionSync(sync);
        }
    }

    private void startServer(String serverName, String groupName, int port) {
        startServer(serverName, groupName, port, 1);
    }

    private void startServer(String serverName, String groupName, int port, int attempt) {
        if (shuttingDown) {
            return;
        }
        if (stopInProgress.contains(serverName)) {
            scheduleStartRetry(serverName, groupName, port, attempt, "Server stoppt noch");
            return;
        }
        if (managedServers.containsKey(serverName)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Server " + serverName + " laeuft bereits");
            return;
        }
        if (!startInProgress.add(serverName)) {
            return;
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Starte Server: " + serverName + " (" + groupName + ") auf Port " + port);

        try {
            if (!isPortAvailable(port)) {
                scheduleStartRetry(serverName, groupName, port, attempt, "Port belegt");
                return;
            }

            if (!hostHasEnoughFreeMemory(serverName, groupName)) {
                sendServerStatus(serverName, groupName, "START_REJECTED");
                return;
            }

            Serverprocess serverProcess = new Serverprocess(serverName, groupName, port, this);
            serverProcess.start();
            managedServers.put(serverName, serverProcess);
            availableMemory = calculateAvailableMemory();
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);

            ConsoleScreenManager.printToTerminal(ConsoleColors.GREEN + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " [OK] Server " + serverName +
                    " erfolgreich gestartet auf Port " + port);

        } catch (IOException e) {
            scheduleStartRetry(serverName, groupName, port, attempt, e.getMessage());
        } catch (Exception e) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Unerwarteter Fehler bei " + serverName + ": " + e.getMessage());
            e.printStackTrace();
            sendServerStatus(serverName, groupName, "FAILED");
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
        } finally {
            startInProgress.remove(serverName);
        }
    }

    /**
     * Eigene Messung vor dem Start, unabhaengig vom Heartbeat-Stand des Masters. Bei zu wenig freiem RAM wird der
     * Start abgelehnt; der Master stellt ihn dann zurueck und waehlt spaeter neu (kein Crash, keine Strafe).
     */
    private boolean hostHasEnoughFreeMemory(String serverName, String groupName) {
        try {
            ConfigManager cfg = new ConfigManager();
            if (!cfg.isHostMemoryCheckEnabled()) {
                return true;
            }
            long required = Math.max(256, cfg.getRamForGroup(groupName));
            long available = HostMemory.availableMb();
            if (HostMemory.canStart(available, required, cfg.getWrapperMinFreeRamMb())) {
                return true;
            }
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX + ConsoleColors.getCurrentTime()
                    + " Start von " + serverName + " abgelehnt: nur " + available + "MB RAM frei, benoetigt "
                    + (cfg.getWrapperMinFreeRamMb() + required / 2) + "MB");
            return false;
        } catch (Exception e) {
            return true; // eine kaputte Messung darf nie Starts verhindern
        }
    }

    private void stopServer(String serverName) {
        stopServer(serverName, true);
    }

    private void stopServer(String serverName, boolean graceful) {
        stopServerAsync(serverName, graceful, null);
    }

    private void stopServerAsync(String serverName, boolean graceful, Runnable afterStop) {
        Serverprocess server = managedServers.get(serverName);
        if (server == null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Server " + serverName + " nicht gefunden");
            if (afterStop != null && !shuttingDown) {
                scheduler.execute(afterStop);
            }
            return;
        }
        if (shuttingDown) {
            graceful = false;
        }
        if (!stopInProgress.add(serverName)) {
            if (afterStop != null && !shuttingDown) {
                scheduler.schedule(afterStop, 1, TimeUnit.SECONDS);
            }
            return;
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Stoppe Server: " + serverName);

        boolean gracefulStop = graceful;
        scheduler.execute(() -> {
            try {
                server.stop(gracefulStop);
            } finally {
                managedServers.remove(serverName, server);
                stopInProgress.remove(serverName);
                availableMemory = calculateAvailableMemory();
                if (afterStop != null && !shuttingDown) {
                    afterStop.run();
                }
            }
        });
    }

    private void restartServer(String serverName) {
        if (shuttingDown) {
            return;
        }
        if (!restartInProgress.add(serverName)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Neustart bereits in Arbeit: " + serverName);
            return;
        }

        Serverprocess server = managedServers.get(serverName);
        if (server == null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Server " + serverName + " nicht gefunden");
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Starte Server neu: " + serverName);

        String groupName = server.getGroupName();
        int serverPort = server.getPort();
        stopServerAsync(serverName, true,
                () -> scheduler.schedule(() -> startServer(serverName, groupName, serverPort, 1),
                        1,
                        TimeUnit.SECONDS));
    }

    private void startHeartbeat() {
        heartbeatTask = scheduler.scheduleAtFixedRate(() -> {
            sendHeartbeat();
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopHeartbeat() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
    }

    private void sendHeartbeat() {
        if (!connected) return;

        Message.WrapperHeartbeat heartbeat = new Message.WrapperHeartbeat();
        heartbeat.wrapperId = wrapperId;
        heartbeat.availableMemory = calculateAvailableMemory();
        heartbeat.cpuUsage = getCpuUsage();
        heartbeat.activeServers = managedServers.size();
        heartbeat.timestamp = System.currentTimeMillis();

        client.sendTCP(heartbeat);
    }

    private void scheduleReconnect() {
        if (reconnecting || shuttingDown) return; // NEU: Pruefe shutdown-Flag

        reconnecting = true;
        reconnectAttempts++;

        if (reconnectAttempts > MAX_RECONNECT_ATTEMPTS) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Maximale Anzahl an Verbindungsversuchen erreicht");
            return;
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                ConsoleColors.getCurrentTime() + " Verbindungsversuch in " +
                (RECONNECT_DELAY_MS / 1000) + " Sekunden... (Versuch " + reconnectAttempts +
                "/" + MAX_RECONNECT_ATTEMPTS + ")");

        scheduler.schedule(() -> {
            if (shuttingDown) return; // NEU: Abbrechen wenn Shutdown laeuft

            reconnecting = false;

            // Client komplett neu erstellen
            if (client != null) {
                try {
                    client.stop();
                    Thread.sleep(200);
                } catch (Exception e) {}
            }

            // Neuer Client
            client = new Client(32768, 8192);
            registerKryoClasses(client.getKryo());
            setupNetworkListener();
            new Thread(client, "KryoNet-Client-" + reconnectAttempts).start();

            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            connectToMaster();
        }, RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void startBackgroundTasks() {
        // Metrics collection
        scheduler.scheduleAtFixedRate(() -> {
            collectAndSendMetrics();
        }, 10, 10, TimeUnit.SECONDS);

        // Server health check
        scheduler.scheduleAtFixedRate(() -> {
            checkServerHealth();
        }, 30, 30, TimeUnit.SECONDS);

        scheduler.scheduleAtFixedRate(() -> {
            checkWrapperHealth();
        }, 15, 15, TimeUnit.SECONDS);
    }

    private void collectAndSendMetrics() {
        if (shuttingDown || !connected) return;

        for (Serverprocess server : managedServers.values()) {
            Message.ServerMetrics metrics = server.collectMetrics();
            if (metrics != null) {
                client.sendTCP(metrics);
            }
        }
    }

    private void checkServerHealth() {
        if (shuttingDown) {
            return;
        }
        List<String> unhealthyServers = new ArrayList<>();

        for (Map.Entry<String, Serverprocess> entry : managedServers.entrySet()) {
            if (stopInProgress.contains(entry.getKey())) {
                continue;
            }
            if (!entry.getValue().isHealthy()) {
                unhealthyServers.add(entry.getKey());
            }
        }

        for (String serverName : unhealthyServers) {
            if (restartInProgress.contains(serverName)) {
                continue;
            }
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Server " + serverName + " ist unhealthy - Neustart wird eingeleitet");
            restartServer(serverName);
        }
    }

    private void scheduleStartRetry(String serverName, String groupName, int port, int attempt, String reason) {
        restartRetryCounts.put(serverName, attempt);
        if (attempt >= START_RETRY_LIMIT) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " FEHLER beim Starten von " + serverName +
                    ": " + reason + " (Retry-Limit erreicht)");
            sendServerStatus(serverName, groupName, "FAILED");
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }
        long backoffSeconds = Math.min(5L, attempt);
        ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                ConsoleColors.getCurrentTime() + " Start von " + serverName + " verschoben (" + reason +
                "), Retry " + attempt + "/" + START_RETRY_LIMIT + " in " + backoffSeconds + "s");
        scheduler.schedule(() -> startServer(serverName, groupName, port, attempt + 1),
                backoffSeconds,
                TimeUnit.SECONDS);
    }

    private boolean isPortAvailable(int port) {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private int calculateAvailableMemory() {
        int usedMemory = managedServers.values().stream()
                .mapToInt(Serverprocess::getAllocatedMemory)
                .sum();
        int estimated = maxMemory - usedMemory;
        if (estimated < 0) {
            estimated = 0;
        }
        return Math.min(maxMemory, estimated);
    }

    private double getCpuUsage() {
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            double system = sunOs.getSystemCpuLoad() * 100.0;
            if (Double.isNaN(system) || system < 0) {
                return 0.0;
            }
            return Math.min(100.0, system);
        }
        return 0.0;
    }

    private int detectUsableWrapperMemoryMb() {
        long totalMb = readOsMemoryMb("getTotalMemorySize");
        if (totalMb <= 0) {
            totalMb = readOsMemoryMb("getTotalPhysicalMemorySize");
        }
        if (totalMb <= 0) {
            totalMb = Runtime.getRuntime().maxMemory() / 1024 / 1024;
        }

        long reserveMb = Math.max(768L, (long) (totalMb * 0.20));
        long usable = totalMb - reserveMb;
        if (usable < 512L) {
            usable = Math.max(512L, totalMb);
        }
        return (int) Math.min(Integer.MAX_VALUE, usable);
    }

    private long readOsMemoryMb(String methodName) {
        try {
            Method method = osBean.getClass().getMethod(methodName);
            Object value = method.invoke(osBean);
            if (value instanceof Number number) {
                long bytes = number.longValue();
                if (bytes > 0) {
                    return bytes / 1024 / 1024;
                }
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private String generateWrapperId() {
        return "Wrapper-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String detectHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }

    private String detectMasterHost() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            return "127.0.0.1";
        }
    }

    private String detectRouteHost() {
        ConfigManager cfg = new ConfigManager();
        String override = firstNonBlank(
                System.getProperty("kallicloud.routeHost"),
                System.getenv("KALLICLOUD_ROUTE_HOST"),
                cfg.getMaster("CloudWrapper.RouteHost")
        );
        if (isExplicitRouteHost(override)) {
            return override.trim();
        }

        String configured = cfg.getMaster("CloudMaster.Network.GameHost");
        String masterHost = cfg.getMasterConnectHost();
        if (isExplicitRouteHost(configured)) {
            if (isLoopbackHost(configured) && !isLoopbackHost(masterHost)) {
                String detected = detectRouteHostViaMaster(masterHost, cfg.getMasterTcpPort());
                if (detected != null && !detected.isBlank() && !isLoopbackHost(detected)) {
                    ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                            ConsoleColors.getCurrentTime() + " GameHost ist loopback, Master ist remote - nutze automatisch routeHost=" + detected);
                    return detected;
                }
            }
            return configured.trim();
        }

        String detected = detectRouteHostViaMaster(masterHost, cfg.getMasterTcpPort());
        if (detected != null && !detected.isBlank()) {
            return detected;
        }
        return detectFirstNonLoopbackAddress();
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private boolean isExplicitRouteHost(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return !"auto".equals(normalized) && !"detect".equals(normalized);
    }

    private String detectRouteHostViaMaster(String masterHost, int masterPort) {
        if (masterHost == null || masterHost.isBlank()) {
            return null;
        }
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(InetAddress.getByName(masterHost.trim()), masterPort > 0 ? masterPort : 54555);
            InetAddress local = socket.getLocalAddress();
            if (local != null && !local.isAnyLocalAddress()) {
                return local.getHostAddress();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String detectFirstNonLoopbackAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface networkInterface = interfaces.nextElement();
                if (!networkInterface.isUp() || networkInterface.isLoopback() || networkInterface.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addresses = networkInterface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isAnyLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return detectMasterHost();
    }

    private boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || normalized.startsWith("127.")) {
            return true;
        }
        try {
            return InetAddress.getByName(normalized).isLoopbackAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isProxyGroup(String groupName) {
        if (groupName == null) {
            return false;
        }
        String group = groupName.toLowerCase(Locale.ROOT);
        return group.contains("proxy") || group.contains("bungee") || group.contains("waterfall") || group.contains("velocity");
    }

    public void sendServerStatus(String serverName, String status) {
        Serverprocess process = managedServers.get(serverName);
        sendServerStatus(serverName, process == null ? null : process.getGroupName(), status);
    }

    public void sendServerStatus(String serverName, String groupName, String status) {
        if (!connected) return;

        Message.ServerStatusMessage message = new Message.ServerStatusMessage();
        message.serverName = serverName;
        message.status = status;
        Serverprocess process = managedServers.get(serverName);
        if (process != null) {
            message.groupName = process.getGroupName();
            message.playerCount = process.getPlayerCount();
            message.maxPlayers = process.getMaxPlayers();
        } else {
            message.groupName = groupName;
        }

        client.sendTCP(message);
    }

    public void sendServerLog(String serverName, String level, String line) {
        if (!connected) {
            return;
        }

        Message.ServerLog log = new Message.ServerLog();
        log.serverName = serverName;
        log.level = level;
        log.message = line;
        log.timestamp = System.currentTimeMillis();
        client.sendTCP(log);
    }

    private void syncManagedServersAfterReconnect() {
        scheduler.schedule(() -> {
            if (!connected) {
                return;
            }

            for (Serverprocess process : managedServers.values()) {
                if (stopInProgress.contains(process.getServerName())) {
                    sendServerStatus(process.getServerName(), "STOPPING");
                    continue;
                }
                sendServerStatus(process.getServerName(), process.isRunning() ? "ONLINE" : "OFFLINE");
                Message.ServerMetrics metrics = process.collectMetrics();
                if (metrics != null) {
                    client.sendTCP(metrics);
                }
            }
        }, 2, TimeUnit.SECONDS);
    }

    private int highCpuStreak = 0;
    private long lastCpuWarnAt = 0L;

    private void checkWrapperHealth() {
        availableMemory = calculateAvailableMemory();
        double cpu = getCpuUsage();
        // Nur bei anhaltend hoher (System-)Last warnen: 4 Messungen in Folge (~60s) und max. alle 10 Minuten.
        if (cpu > 95.0) {
            highCpuStreak++;
            long now = System.currentTimeMillis();
            if (highCpuStreak >= 4 && now - lastCpuWarnAt > 600_000L) {
                lastCpuWarnAt = now;
                CentralLogger.warn("Wrapper/" + wrapperId, "CPU anhaltend kritisch (System-Last): " + String.format("%.2f", cpu) + "%");
            }
        } else {
            highCpuStreak = 0;
        }
        if (availableMemory < 512) {
            CentralLogger.warn("Wrapper/" + wrapperId, "Wenig freier RAM: " + availableMemory + "MB");
        }
    }

    private void reloadLocalConfig(Message.ConfigUpdate update) {
        try {
            ConfigManager manager = new ConfigManager();
            manager.reloadAllConfigs();
            CentralLogger.audit("wrapper:" + wrapperId, "config_reload", update.configType);
        } catch (Exception e) {
            CentralLogger.error("Wrapper/" + wrapperId, "Config-Reload fehlgeschlagen", e);
        }
    }

    public void shutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Wrapper wird heruntergefahren...");

        // Stop heartbeat and background tasks first to avoid restarts during shutdown.
        stopHeartbeat();
        scheduler.shutdownNow();

        // Stop all servers
        List<Serverprocess> servers = new ArrayList<>(managedServers.values());
        managedServers.clear();
        // Alle Server parallel sauber stoppen (Stop-Befehl, Timeout aus CloudMaster.Servers.StopTimeoutSeconds)
        List<Thread> stopThreads = new ArrayList<>();
        for (Serverprocess server : servers) {
            Thread t = new Thread(() -> {
                try {
                    server.stop(true, true);
                } catch (Exception ignored) {
                }
            }, "ShutdownStop-" + server.getServerName());
            t.start();
            stopThreads.add(t);
        }
        for (Thread t : stopThreads) {
            try {
                t.join(120_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        availableMemory = calculateAvailableMemory();

        // Disconnect from master
        if (client != null) {
            client.stop();
        }
        connected = false;
        reconnecting = false;

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Wrapper heruntergefahren");
    }

    // Getters
    public Client getClient() {
        return client;
    }

    public String getWrapperId() {
        return wrapperId;
    }

    public String getRouteHost() {
        return routeHost;
    }

    public boolean isConnected() {
        return connected;
    }

    public Map<String, Serverprocess> getManagedServers() {
        return new HashMap<>(managedServers);
    }

    public Set<String> getRestartInProgress() {
        return Set.copyOf(restartInProgress);
    }

    public Map<String, Integer> getRestartRetryCounts() {
        return new HashMap<>(restartRetryCounts);
    }
}



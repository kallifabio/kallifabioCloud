/**
 * Erstellt von Gamer_Kidd_LP | kallifabio
 * am 03.10.2024 um 18:21
 * Projektname: KalliCloud
 * Packagename: de.kallifabio.cloudsystem
 */

package de.kallifabio.cloud.master;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryonet.Connection;
import com.esotericsoftware.kryonet.Listener;
import com.esotericsoftware.kryonet.Server;
import de.kallifabio.cloud.data.CloudDataStore;
import de.kallifabio.cloud.libs.console.ConsoleColors;
import de.kallifabio.cloud.libs.Message;
import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.cluster.ClusterManager;
import de.kallifabio.cloud.master.backup.BackupManager;
import de.kallifabio.cloud.master.events.EventTimelineService;
import de.kallifabio.cloud.master.lifecycle.ServerLifecycleOrchestrator;
import de.kallifabio.cloud.master.lifecycle.ServerLifecycleState;
import de.kallifabio.cloud.master.loadbalancer.LoadBalancerManager;
import de.kallifabio.cloud.master.monitoring.MonitoringService;
import de.kallifabio.cloud.master.player.PlayerSessionManager;
import de.kallifabio.cloud.master.permissions.PermissionGroup;
import de.kallifabio.cloud.master.permissions.PermissionEnforcer;
import de.kallifabio.cloud.master.permissions.PermissionSyncService;
import de.kallifabio.cloud.master.queue.PlayerQueueManager;
import de.kallifabio.cloud.master.overload.OverloadGuard;
import de.kallifabio.cloud.module.ModuleManager;
import de.kallifabio.cloud.master.recovery.CrashLoopGuard;
import de.kallifabio.cloud.master.recovery.IncidentReportService;
import de.kallifabio.cloud.master.scaling.AutoScalingManager;
import de.kallifabio.cloud.master.template.TemplateManager;
import de.kallifabio.cloud.wrapper.Wrapper;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Master {

    private static Master instance;
    private Server server;
    private String masterHost = detectIp();
    private Integer masterPort = 54555;
    private Integer masterUdpPort = 54777;
    private ConfigManager configManager;
    private Wrapper wrapper;

    // Enterprise Features
    private ClusterManager clusterManager;
    private AutoScalingManager autoScalingManager;
    private MonitoringService monitoringService;
    private LoadBalancerManager loadBalancerManager;
    private PlayerQueueManager playerQueueManager;
    private CloudDataStore dataStore;
    private PlayerSessionManager playerSessionManager;
    private TemplateManager templateManager;
    private PermissionSyncService permissionSyncService;
    private PermissionEnforcer permissionEnforcer;
    private EventTimelineService eventTimelineService;
    private ServerLifecycleOrchestrator lifecycleOrchestrator;
    private IncidentReportService incidentReportService;
    private BackupManager backupManager;
    private final de.kallifabio.cloud.master.backup.RemoteBackupTasks remoteBackupTasks = new de.kallifabio.cloud.master.backup.RemoteBackupTasks();
    private CrashLoopGuard crashLoopGuard;
    private OverloadGuard overloadGuard;
    private ModuleManager moduleManager;
    private NetworkMaintenance networkMaintenance;
    private ScheduledExecutorService executorService;

    // Connected Wrappers Management
    private final Map<Integer, WrapperConnection> connectedWrappers = new ConcurrentHashMap<>();
    private final Map<String, ServerInstance> runningServers = new ConcurrentHashMap<>();
    private final Set<String> restartInProgress = ConcurrentHashMap.newKeySet();
    private final Set<String> stopInProgress = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> restartRetryCounts = new ConcurrentHashMap<>();
    private final Map<String, Integer> serverFailureCounts = new ConcurrentHashMap<>();

    // Port Management
    private int nextAvailablePort;
    private final Set<Integer> usedPorts = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> serverPorts = new ConcurrentHashMap<>();

    // Feste Ports für erste Server
    private int FIRST_PROXY_PORT;
    private int FIRST_LOBBY_PORT;

    // Cluster State
    private String masterId = UUID.randomUUID().toString();
    private boolean isPrimaryMaster = true;
    private Set<String> clusterPeers = ConcurrentHashMap.newKeySet();
    private static final long SERVER_HEARTBEAT_TIMEOUT_MS = 30000;
    private static final long SERVER_STARTING_TIMEOUT_MS = 120000;
    private static final long WRAPPER_PONG_TIMEOUT_MS = 20000;
    private static final int RESTART_PORT_RETRY_LIMIT = 8;
    private static final int FAILURE_QUARANTINE_THRESHOLD = 3;
    private volatile boolean shuttingDown = false;
    private volatile boolean shutdownCompleted = false;

    public void start() {
        instance = this;
        executorService = Executors.newScheduledThreadPool(10);

        // Initialize Configuration ZUERST
        this.configManager = new ConfigManager();
        this.dataStore = new CloudDataStore();
        this.dataStore.initialize(configManager);
        this.playerSessionManager = new PlayerSessionManager(dataStore);
        this.templateManager = new TemplateManager();
        this.permissionSyncService = new PermissionSyncService(this, dataStore);
        this.permissionEnforcer = new PermissionEnforcer(permissionSyncService);
        this.eventTimelineService = new EventTimelineService();
        this.lifecycleOrchestrator = new ServerLifecycleOrchestrator(eventTimelineService);
        this.incidentReportService = new IncidentReportService(eventTimelineService);
        this.backupManager = new BackupManager(eventTimelineService, name -> {
            ServerInstance si = runningServers.get(name);
            return si != null && !"OFFLINE".equalsIgnoreCase(si.status) && !"FAILED".equalsIgnoreCase(si.status);
        });
        this.crashLoopGuard = new CrashLoopGuard(configManager, eventTimelineService,
                (component, id, message) -> {
                    if (monitoringService != null) {
                        monitoringService.raiseAlert("CRITICAL", component, id, message);
                    }
                });
        this.overloadGuard = new OverloadGuard(configManager, eventTimelineService);
        this.moduleManager = new ModuleManager(this);
        this.networkMaintenance = new NetworkMaintenance(configManager, eventTimelineService);

        // Lade Port-Konfiguration aus Config
        this.FIRST_PROXY_PORT = configManager.getFirstProxyPort();
        this.FIRST_LOBBY_PORT = configManager.getFirstLobbyPort();
        this.nextAvailablePort = configManager.getDynamicPortStart();

        // Resolve master network settings from config
        this.masterHost = configManager.getMaster("CloudMaster.Hostname") == null
                ? detectIp()
                : configManager.getMaster("CloudMaster.Hostname");
        this.masterPort = configManager.getMasterTcpPort();
        this.masterUdpPort = configManager.getMasterUdpPort();

        // Initialize Server
        server = new Server(32768, 8192);
        Kryo kryo = server.getKryo();

        // Register all message types
        registerKryoClasses(kryo);

        // Initialize Enterprise Components
        initializeEnterpriseComponents();
        ensureDefaultPermissionGroup();

        // Setup Network Listener
        setupNetworkListener();

        // Bind and Start Server
        try {
            server.bind(masterPort, masterUdpPort);
        } catch (IOException e) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " FEHLER: Konnte Server nicht binden: " + e.getMessage());
            throw new RuntimeException(e);
        }
        server.start();

        // Start Enterprise Services
        startEnterpriseServices();

        // Add Shutdown Hook
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown));

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Cloud-Master gestartet auf IP: " + masterHost + " | Master-ID: " + masterId);
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Port-Konfiguration:");
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + "  - Proxy-1: " + FIRST_PROXY_PORT);
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + "  - Lobby-1: " + FIRST_LOBBY_PORT);
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + "  - Dynamisch ab: " + nextAvailablePort);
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

        // Arrays für byte[]
        kryo.register(Message.WrapperTask.class);
        kryo.register(Message.WrapperTaskResult.class);
        kryo.register(byte[].class);
    }

    // Port Management Methods
    public synchronized int assignPort(String serverName, String groupName) {
        // Feste Ports für erste Server (aus Config)
        if (serverName.equals("Proxy-1")) {
            usedPorts.add(FIRST_PROXY_PORT);
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Fester Port zugewiesen: " + serverName + " -> " + FIRST_PROXY_PORT);
            return FIRST_PROXY_PORT;
        }

        if (serverName.equals("Lobby-1")) {
            usedPorts.add(FIRST_LOBBY_PORT);
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Fester Port zugewiesen: " + serverName + " -> " + FIRST_LOBBY_PORT);
            return FIRST_LOBBY_PORT;
        }

        // Für alle anderen Server: Dynamische Zuweisung
        int port = nextAvailablePort;
        while (usedPorts.contains(port) || !isPortAvailable(port)) {
            port++;
            if (port > 65535) {
                throw new RuntimeException("Keine verfügbaren Ports mehr!");
            }
        }
        usedPorts.add(port);
        nextAvailablePort = port + 1;

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Dynamischer Port zugewiesen: " + serverName + " -> " + port);
        return port;
    }

    public synchronized void releasePort(int port) {
        usedPorts.remove(port);
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Port freigegeben: " + port);
    }

    private boolean isPortAvailable(int port) {
        try (ServerSocket socket = new ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public int getServerPort(String serverName) {
        return serverPorts.getOrDefault(serverName, -1);
    }

    private void initializeEnterpriseComponents() {
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Initialisiere Enterprise-Komponenten...");

        clusterManager = new ClusterManager(this, masterId);
        autoScalingManager = new AutoScalingManager(this, configManager);
        monitoringService = new MonitoringService(this);
        loadBalancerManager = new LoadBalancerManager(this);
        playerQueueManager = new PlayerQueueManager(this, loadBalancerManager, dataStore);

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Enterprise-Komponenten initialisiert");
    }

    private void setupNetworkListener() {
        server.addListener(new Listener() {
            @Override
            public void received(Connection connection, Object object) {
                handleMessage(connection, object);
            }

            @Override
            public void connected(Connection connection) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                        " Neue Verbindung: " + connection.getRemoteAddressTCP());
            }

            @Override
            public void disconnected(Connection connection) {
                handleDisconnection(connection);
            }

            @Override
            public void idle(Connection connection) {
                WrapperConnection wrapper = connectedWrappers.get(connection.getID());
                if (wrapper != null && System.currentTimeMillis() - wrapper.lastHeartbeat > 30000) {
                    ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                            " Wrapper " + wrapper.wrapperId + " ist idle - Trennung wird eingeleitet");
                    connection.close();
                }
            }

            public void exceptionCaught(Connection connection, Throwable cause) {
                if (cause instanceof IOException) {
                    ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                            " IO-Fehler: " + cause.getMessage());
                } else {
                    ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                            " Unerwarteter Fehler: " + cause.getMessage());
                    cause.printStackTrace();
                }
            }
        });
    }

    private void handleMessage(Connection connection, Object object) {
        if (object instanceof Message.WrapperTaskResult result) {
            remoteBackupTasks.complete(result.taskId, result.success, result.message, null);
            if (!result.success) {
                CentralLogger.warn("Backup", "Wrapper-Auftrag " + result.taskId + " fehlgeschlagen: " + result.message);
            }
            return;
        }
        if (object instanceof Message.WrapperRegister) {
            handleWrapperRegister(connection, (Message.WrapperRegister) object);
        } else if (object instanceof Message.WrapperHeartbeat) {
            handleWrapperHeartbeat(connection, (Message.WrapperHeartbeat) object);
        } else if (object instanceof Message.Pong) {
            handlePong(connection, (Message.Pong) object);
        } else if (object instanceof Message.Ping) {
            handlePing(connection, (Message.Ping) object);
        } else if (object instanceof Message.ServerStatusMessage) {
            handleServerStatus(connection, (Message.ServerStatusMessage) object);
        } else if (object instanceof Message.ServerMetrics) {
            handleServerMetrics(connection, (Message.ServerMetrics) object);
        } else if (object instanceof Message.ServerLog) {
            handleServerLog((Message.ServerLog) object);
        } else if (object instanceof Message.ServerCommand) {
            handleServerCommand(connection, (Message.ServerCommand) object);
        } else if (object instanceof Message.PlayerJoinRequest) {
            handlePlayerJoinRequest(connection, (Message.PlayerJoinRequest) object);
        } else if (object instanceof Message.PlayerConnectRequest) {
            handlePlayerConnectRequest(connection, (Message.PlayerConnectRequest) object);
        } else if (object instanceof Message.QueueKeepAlive) {
            handleQueueKeepAlive((Message.QueueKeepAlive) object);
        } else if (object instanceof Message.ClusterSync) {
            handleClusterSync(connection, (Message.ClusterSync) object);
        } else if (object instanceof Message.ServerListRequest) {
            handleServerListRequest(connection, (Message.ServerListRequest) object);
        } else if (object instanceof Message.PluginHeartbeat) {
            handlePluginHeartbeat((Message.PluginHeartbeat) object);
        } else if (object instanceof Message.ConfigUpdate) {
            handleConfigUpdate((Message.ConfigUpdate) object);
        }
    }

    private void handlePluginStatus(Message.ServerStatusMessage msg) {
        ServerInstance server = runningServers.get(msg.serverName);
        if (server != null) {
            server.status = msg.status;
            server.playerCount = msg.playerCount;
            server.maxPlayers = msg.maxPlayers;
        }
    }

    private void handleServerListRequest(Connection connection, Message.ServerListRequest request) {
        Message.ServerListResponse response = new Message.ServerListResponse();
        response.requestId = request.requestId;
        response.servers = new ArrayList<>();

        for (ServerInstance server : runningServers.values()) {
            if (request.groupName == null || server.groupName.equals(request.groupName)) {
                Message.ServerInfo info = new Message.ServerInfo();
                info.serverName = server.serverName;
                info.groupName = server.groupName;
                info.status = server.status;
                info.playerCount = server.playerCount;
                info.maxPlayers = server.maxPlayers;
                info.tps = server.tps;
                info.lastUpdate = server.lastUpdate;
                response.servers.add(info);
            }
        }

        connection.sendTCP(response);
    }

    private void handlePluginHeartbeat(Message.PluginHeartbeat heartbeat) {
        ServerInstance server = runningServers.get(heartbeat.serverName);
        if (server != null) {
            server.playerCount = heartbeat.playerCount;
            server.maxPlayers = heartbeat.maxPlayers;
            server.tps = heartbeat.tps;
            server.lastUpdate = System.currentTimeMillis();
        }
    }

    /** Vergleich in konstanter Zeit, damit der Token nicht per Timing erraten werden kann. */
    private boolean isWrapperTokenValid(String presented) {
        if (!configManager.isWrapperTokenRequired()) {
            return true;
        }
        String expected = configManager.getWrapperToken();
        if (expected.isEmpty() || presented == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                presented.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void handleWrapperRegister(Connection connection, Message.WrapperRegister message) {
        if (!isWrapperTokenValid(message.token)) {
            String remote = connection.getRemoteAddressTCP() == null ? "unknown" : connection.getRemoteAddressTCP().toString();
            CentralLogger.warn("Security", "Wrapper-Registrierung abgelehnt (falscher oder fehlender Token): "
                    + message.wrapperId + " von " + remote);
            eventTimelineService.publish("WRAPPER_AUTH_FAILED", "wrapper:" + message.wrapperId, "CRITICAL",
                    "Wrapper registration rejected: invalid token", Map.of("wrapperId", String.valueOf(message.wrapperId), "remote", remote));
            Message.WrapperRegisterAck denied = new Message.WrapperRegisterAck();
            denied.masterId = masterId;
            denied.success = false;
            connection.sendTCP(denied);
            connection.close();
            return;
        }
        WrapperConnection wrapper = new WrapperConnection(
                message.wrapperId,
                connection,
                message.hostname,
                message.routeHost,
                message.maxMemory,
                message.availableMemory
        );

        connectedWrappers.put(connection.getID(), wrapper);

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Wrapper registriert: " + message.wrapperId + " | RAM: " +
                message.availableMemory + "MB / " + message.maxMemory + "MB");
        eventTimelineService.publish("WRAPPER_JOIN", "wrapper:" + message.wrapperId, "INFO",
                "Wrapper connected", Map.of(
                        "wrapperId", message.wrapperId,
                        "hostname", message.hostname == null ? "" : message.hostname,
                        "routeHost", message.routeHost == null ? "" : message.routeHost,
                        "maxMemory", message.maxMemory,
                        "availableMemory", message.availableMemory
                ));

        Message.WrapperRegisterAck ack = new Message.WrapperRegisterAck();
        ack.masterId = masterId;
        ack.success = true;
        ack.assignedId = message.wrapperId;
        connection.sendTCP(ack);

        clusterManager.notifyWrapperJoined(wrapper);
        resyncRoutesAfterWrapperJoin(wrapper);
    }

    private void resyncRoutesAfterWrapperJoin(WrapperConnection wrapper) {
        if (wrapper == null) {
            return;
        }
        for (ServerInstance server : runningServers.values()) {
            if (!wrapper.wrapperId.equalsIgnoreCase(server.wrapperId)) {
                continue;
            }
            if (isProxyGroup(server.groupName)) {
                syncAllBackendRoutesToProxyWrapper(wrapper.wrapperId);
            } else {
                syncBackendRouteToProxies(server, true);
            }
        }
    }

    private void handleWrapperHeartbeat(Connection connection, Message.WrapperHeartbeat heartbeat) {
        WrapperConnection wrapper = connectedWrappers.get(connection.getID());
        if (wrapper != null) {
            wrapper.updateHeartbeat(heartbeat.availableMemory, heartbeat.cpuUsage, heartbeat.activeServers);

            monitoringService.recordWrapperMetrics(wrapper);
        }
    }

    private void handlePong(Connection connection, Message.Pong pong) {
        WrapperConnection wrapper = connectedWrappers.get(connection.getID());
        if (wrapper != null) {
            wrapper.markPong(pong.pingTimestamp);
        }
    }

    private void handlePing(Connection connection, Message.Ping ping) {
        Message.Pong pong = new Message.Pong();
        pong.sourceId = masterId;
        pong.pingTimestamp = ping.timestamp;
        pong.timestamp = System.currentTimeMillis();
        connection.sendTCP(pong);
    }

    private void handleServerStatus(Connection connection, Message.ServerStatusMessage message) {
        ServerInstance instance = runningServers.get(message.serverName);
        boolean recoverableStatus = "ONLINE".equalsIgnoreCase(message.status) || "STARTING".equalsIgnoreCase(message.status);
        if (recoverableStatus && stopInProgress.contains(message.serverName)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Ignoriere Status " + message.status + " von " +
                    message.serverName + " waehrend STOPPING aktiv ist");
            return;
        }
        if (instance == null && recoverableStatus && message.groupName != null && !message.groupName.isBlank()) {
            WrapperConnection wrapper = connectedWrappers.get(connection.getID());
            String wrapperId = wrapper != null ? wrapper.wrapperId : "unknown";
            instance = new ServerInstance(
                    message.serverName,
                    message.groupName,
                    wrapperId,
                    configManager.getRamForGroup(message.groupName)
            );
            runningServers.put(message.serverName, instance);
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Wiederhergestellt nach Reconnect: " + message.serverName + " (" + message.groupName + ")");
        }

        if ("START_REJECTED".equalsIgnoreCase(message.status)) {
            handleStartRejected(connection, instance, message);
            return;
        }

        if (instance != null) {
            if (message.playerCount >= 0) {
                instance.playerCount = Math.max(0, message.playerCount);
            }
            if (message.maxPlayers > 0) {
                instance.maxPlayers = message.maxPlayers;
            }

            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Server Status: " + message.serverName + " -> " + message.status);
            ServerLifecycleState targetState = ServerLifecycleState.fromStatus(message.status);
            if (("OFFLINE".equalsIgnoreCase(message.status) || "KILLED".equalsIgnoreCase(message.status))
                    && stopInProgress.contains(message.serverName)) {
                targetState = ServerLifecycleState.OFFLINE;
            }
            lifecycleOrchestrator.transition(instance, targetState, "wrapper status update: " + message.status);

            if ("ONLINE".equalsIgnoreCase(message.status)) {
                loadBalancerManager.releaseServerReservation(message.serverName);
                stopInProgress.remove(message.serverName);
                restartInProgress.remove(message.serverName);
                restartRetryCounts.remove(message.serverName);
                if (isProxyGroup(instance.groupName)) {
                    syncAllBackendRoutesToProxyWrapper(instance.wrapperId);
                } else {
                    syncBackendRouteToProxies(instance, true);
                }
                autoScalingManager.checkScalingNeeded(message.serverName);
            } else if ("OFFLINE".equalsIgnoreCase(message.status)
                    || "KILLED".equalsIgnoreCase(message.status)
                    || "CRASHED".equalsIgnoreCase(message.status)
                    || "FAILED".equalsIgnoreCase(message.status)) {
                if (shuttingDown) {
                    cleanupStoppedServer(instance, false);
                    return;
                }
                boolean expectedStop = stopInProgress.remove(message.serverName);
                boolean restarting = restartInProgress.contains(message.serverName);
                boolean failureStatus = "CRASHED".equalsIgnoreCase(message.status)
                        || "KILLED".equalsIgnoreCase(message.status)
                        || "FAILED".equalsIgnoreCase(message.status);
                if (failureStatus && !expectedStop) {
                    handleServerFailure(instance, true);
                    return;
                }
                cleanupStoppedServer(instance, restarting);
            }
        }
    }

    /** Der Wrapper hat den Start mangels echtem freien RAM abgelehnt: kein Absturz, sondern zurueckstellen. */
    private void handleStartRejected(Connection connection, ServerInstance instance, Message.ServerStatusMessage message) {
        WrapperConnection wrapper = connectedWrappers.get(connection.getID());
        String wrapperId = wrapper != null ? wrapper.wrapperId : (instance != null ? instance.wrapperId : "unknown");
        overloadGuard.markWrapperRejected(wrapperId, 60_000L);
        ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX + ConsoleColors.getCurrentTime()
                + " Wrapper " + wrapperId + " hat den Start von " + message.serverName + " wegen zu wenig freiem RAM abgelehnt");
        eventTimelineService.publish("SERVER_START_REJECTED", "wrapper:" + wrapperId, "WARNING",
                "Wrapper rejected start: not enough free host memory",
                Map.of("server", String.valueOf(message.serverName), "wrapper", wrapperId));
        if (instance != null) {
            loadBalancerManager.releaseServerReservation(instance.serverName);
            cleanupStoppedServer(instance, false);
        }
        if (message.groupName != null && !message.groupName.isBlank()) {
            overloadGuard.defer(message.serverName, message.groupName);
        }
    }

    private void cleanupStoppedServer(ServerInstance instance, boolean keepRestartState) {
        if (!isProxyGroup(instance.groupName)) {
            syncBackendRouteToProxies(instance, false);
        }
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.OFFLINE,
                keepRestartState ? "cleanup before restart" : "server stopped");
        int clearedPlayers = playerSessionManager == null ? 0 : playerSessionManager.clearServerAssignments(instance.serverName);
        int clearedAffinities = loadBalancerManager == null ? 0 : loadBalancerManager.removeServerTracking(instance.serverName);
        if (clearedPlayers > 0 || clearedAffinities > 0) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Cleanup fuer " + instance.serverName +
                    ": sessions=" + clearedPlayers + ", affinities=" + clearedAffinities);
        }
        Integer releasedPort = serverPorts.remove(instance.serverName);
        if (releasedPort != null) {
            releasePort(releasedPort);
        }
        runningServers.remove(instance.serverName);
        if (!keepRestartState) {
            restartInProgress.remove(instance.serverName);
            restartRetryCounts.remove(instance.serverName);
        }
    }

    private void handleServerMetrics(Connection connection, Message.ServerMetrics metrics) {
        ServerInstance instance = runningServers.get(metrics.serverName);
        if (instance == null) {
            WrapperConnection wrapper = connectedWrappers.get(connection.getID());
            String group = (metrics.groupName != null && !metrics.groupName.isBlank())
                    ? metrics.groupName
                    : inferGroupFromServerName(metrics.serverName);
            String wrapperId = wrapper != null ? wrapper.wrapperId : "unknown";
            instance = new ServerInstance(metrics.serverName, group, wrapperId, configManager.getRamForGroup(group));
            runningServers.put(metrics.serverName, instance);
        }

        if (instance != null) {
            instance.updateMetrics(metrics.playerCount, metrics.maxPlayers, metrics.tps, metrics.memoryUsage);
            instance.cpuUsage = Math.max(0.0, metrics.cpuUsage);
            instance.networkInBytes = Math.max(0L, metrics.networkInBytes);
            instance.networkOutBytes = Math.max(0L, metrics.networkOutBytes);
            instance.networkMode = metrics.networkMode == null ? "NONE" : metrics.networkMode;
            instance.diskReadBytes = Math.max(0L, metrics.diskReadBytes);
            instance.diskWriteBytes = Math.max(0L, metrics.diskWriteBytes);

            monitoringService.recordServerMetrics(instance);
            loadBalancerManager.updateServerLoad(metrics);
            autoScalingManager.evaluateMetrics(metrics);
        }
    }

    private void handleServerCommand(Connection connection, Message.ServerCommand command) {
        if ("START".equalsIgnoreCase(command.command)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Starte Server: " + command.serverName);
            startServer(command.serverName, command.groupName);
        } else if ("STOP".equalsIgnoreCase(command.command)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Stoppe Server: " + command.serverName);
            stopServer(command.serverName);
        } else if ("RESTART".equalsIgnoreCase(command.command)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Starte Server neu: " + command.serverName);
            restartServer(command.serverName);
        }
    }

    private void handlePlayerJoinRequest(Connection connection, Message.PlayerJoinRequest request) {
        if (request.playerUuid == null || request.playerUuid.isBlank()) {
            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.success = false;
            response.message = "Invalid player UUID";
            connection.sendTCP(response);
            return;
        }

        if (playerSessionManager.isDuplicateConnection(request.playerUuid)) {
            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.playerUuid = request.playerUuid;
            response.success = false;
            response.message = "Duplicate connection detected";
            connection.sendTCP(response);
            return;
        }

        playerSessionManager.touch(request.playerUuid);

        if (!permissionEnforcer.canJoinNetwork(request.playerUuid)) {
            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.playerUuid = request.playerUuid;
            response.success = false;
            response.message = "Missing permission: cloud.join";
            connection.sendTCP(response);
            return;
        }

        if (!permissionEnforcer.canJoinGroup(request.playerUuid, request.groupName)) {
            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.playerUuid = request.playerUuid;
            response.success = false;
            response.message = "Missing permission for group " + request.groupName;
            connection.sendTCP(response);
            return;
        }

        boolean staffBypass = request.priority >= 100 || permissionEnforcer.canBypassMaintenance(request.playerUuid);
        boolean vipBypass = request.priority >= 50 || permissionEnforcer.canBypassServerFull(request.playerUuid);

        if (configManager.isMaintenanceMode(request.groupName) && !staffBypass) {
            List<String> whitelist = configManager.getGroupWhitelist(request.groupName);
            if (!whitelist.contains(request.playerUuid)) {
                Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
                response.playerUuid = request.playerUuid;
                response.success = false;
                response.message = "Group is in maintenance mode";
                connection.sendTCP(response);
                return;
            }
        }

        String lastServer = playerSessionManager.getLastServer(request.playerUuid);
        if (lastServer != null && !lastServer.isBlank()) {
            ServerInstance previous = runningServers.get(lastServer);
            if (isJoinTargetAllowed(previous, request.groupName, request.playerUuid, staffBypass, vipBypass)) {
                Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
                response.playerUuid = request.playerUuid;
                response.targetServer = lastServer;
                response.success = true;
                response.message = "Reconnecting to last server";
                connection.sendTCP(response);
                playerSessionManager.assignServer(request.playerUuid, lastServer);
                return;
            }
        }

        String targetServer = loadBalancerManager.getBestServer(request.groupName, request.playerUuid);
        if (targetServer == null && vipBypass) {
            targetServer = loadBalancerManager.getBestServerAllowFull(request.groupName, request.playerUuid);
        }

        if (targetServer != null) {
            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.playerUuid = request.playerUuid;
            response.targetServer = targetServer;
            response.success = true;
            connection.sendTCP(response);
            playerSessionManager.assignServer(request.playerUuid, targetServer);
            permissionSyncService.syncPlayerPermissions(request.playerUuid);
            notifyFriendsAboutLogin(request.playerUuid, targetServer);
        } else {
            if (permissionEnforcer.canBypassQueue(request.playerUuid)) {
                Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
                response.playerUuid = request.playerUuid;
                response.success = false;
                response.message = "No server available (queue bypass active)";
                connection.sendTCP(response);
                return;
            }
            playerQueueManager.addToQueue(request.playerUuid, request.groupName);

            Message.PlayerJoinResponse response = new Message.PlayerJoinResponse();
            response.playerUuid = request.playerUuid;
            response.success = false;
            response.queuePosition = playerQueueManager.getQueuePosition(request.playerUuid, request.groupName);
            response.message = "No server available, added to queue";
            connection.sendTCP(response);
        }
    }

    private boolean isJoinTargetAllowed(ServerInstance target, String requestedGroup, String playerUuid,
                                        boolean maintenanceBypass, boolean fullBypass) {
        if (target == null || !target.isOnline() || !target.isHealthy()) {
            return false;
        }
        if (requestedGroup == null || target.groupName == null || !target.groupName.equalsIgnoreCase(requestedGroup)) {
            return false;
        }
        if (loadBalancerManager.isWrapperDraining(target.wrapperId)) {
            return false;
        }
        if (configManager.isMaintenanceMode(target.groupName) && !maintenanceBypass) {
            List<String> whitelist = configManager.getGroupWhitelist(target.groupName);
            if (!whitelist.contains(playerUuid)) {
                return false;
            }
        }
        return fullBypass || target.maxPlayers <= 0 || target.playerCount < target.maxPlayers;
    }

    private void handleClusterSync(Connection connection, Message.ClusterSync sync) {
        clusterManager.handleSyncMessage(sync);
    }

    private void handleServerLog(Message.ServerLog log) {
        String source = "Server/" + log.serverName;
        if ("ERROR".equalsIgnoreCase(log.level)) {
            CentralLogger.error(source, log.message);
        } else if ("WARN".equalsIgnoreCase(log.level) || "WARNING".equalsIgnoreCase(log.level)) {
            CentralLogger.warn(source, log.message);
        } else if ("DEBUG".equalsIgnoreCase(log.level)) {
            CentralLogger.debug(source, log.message);
        } else {
            CentralLogger.info(source, log.message);
        }
    }

    private void handleConfigUpdate(Message.ConfigUpdate update) {
        reloadConfiguration("remote:" + update.configType);
    }

    private void handleQueueKeepAlive(Message.QueueKeepAlive keepAlive) {
        playerQueueManager.markQueueActivity(keepAlive.playerUuid, keepAlive.groupName);
    }

    private void handlePlayerConnectRequest(Connection connection, Message.PlayerConnectRequest request) {
        if (!permissionEnforcer.canSwitchServer(request.playerUuid)) {
            sendConnectResponse(connection, request.playerUuid, false, null, "Missing permission: cloud.server.switch");
            return;
        }

        String target = request.targetServer;
        if (target == null || target.isBlank()) {
            sendConnectResponse(connection, request.playerUuid, false, null, "targetServer required");
            return;
        }

        if ("hub".equalsIgnoreCase(target)) {
            if (!permissionEnforcer.canUseHub(request.playerUuid)) {
                sendConnectResponse(connection, request.playerUuid, false, null, "Missing permission: cloud.hub");
                return;
            }
            String lobby = loadBalancerManager.getBestServer("Lobby", request.playerUuid);
            if (lobby == null) {
                sendConnectResponse(connection, request.playerUuid, false, null, "No lobby available");
                return;
            }
            target = lobby;
        }

        ServerInstance instance = runningServers.get(target);
        if (instance == null || !"ONLINE".equals(instance.status)) {
            sendConnectResponse(connection, request.playerUuid, false, null, "Target server offline");
            return;
        }

        if (configManager.isMaintenanceMode(instance.groupName) && !permissionEnforcer.canBypassMaintenance(request.playerUuid)) {
            List<String> whitelist = configManager.getGroupWhitelist(instance.groupName);
            if (!whitelist.contains(request.playerUuid)) {
                sendConnectResponse(connection, request.playerUuid, false, null, "Target group in maintenance");
                return;
            }
        }

        if (instance.playerCount >= instance.maxPlayers && !permissionEnforcer.canBypassServerFull(request.playerUuid)) {
            sendConnectResponse(connection, request.playerUuid, false, null, "Target server full");
            return;
        }

        Message.PlayerTransfer transfer = new Message.PlayerTransfer();
        transfer.playerUuid = request.playerUuid;
        transfer.fromServer = request.fromServer;
        transfer.toServer = target;
        transfer.reason = "Manual switch";
        server.sendToAllTCP(transfer);
        playerSessionManager.assignServer(request.playerUuid, target);
        sendConnectResponse(connection, request.playerUuid, true, target, "Switch initiated");
    }

    private void sendConnectResponse(Connection connection, String playerUuid, boolean success, String targetServer, String message) {
        Message.PlayerConnectResponse response = new Message.PlayerConnectResponse();
        response.playerUuid = playerUuid;
        response.success = success;
        response.targetServer = targetServer;
        response.message = message;
        connection.sendTCP(response);
    }

    private void handleDisconnection(Connection connection) {
        WrapperConnection wrapper = connectedWrappers.remove(connection.getID());
        if (wrapper != null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Wrapper getrennt: " + wrapper.wrapperId);
            eventTimelineService.publish("WRAPPER_LEAVE", "wrapper:" + wrapper.wrapperId,
                    shuttingDown ? "INFO" : "WARNING",
                    "Wrapper disconnected", Map.of("wrapperId", wrapper.wrapperId, "shuttingDown", shuttingDown));

            if (!shuttingDown) {
                runningServers.values().stream()
                        .filter(s -> s.wrapperId.equals(wrapper.wrapperId))
                        .toList()
                        .forEach(s -> {
                            if (stopInProgress.remove(s.serverName) || restartInProgress.contains(s.serverName)) {
                                ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                                        ConsoleColors.getCurrentTime() + " Wrapper-Disconnect waehrend Stop/Restart von " +
                                        s.serverName + " - keine Crash-Recovery gestartet");
                                cleanupStoppedServer(s, restartInProgress.contains(s.serverName));
                                return;
                            }
                            handleServerFailure(s, true);
                        });
            }

            clusterManager.notifyWrapperLeft(wrapper);
        }
    }

    public boolean isProxyGroup(String groupName) {
        if (groupName == null) {
            return false;
        }
        String g = groupName.toLowerCase(Locale.ROOT);
        return g.contains("proxy") || g.contains("bungee") || g.contains("waterfall") || g.contains("velocity");
    }

    private String resolveWrapperRouteHost(String wrapperId) {
        WrapperConnection wrapper = getWrapperById(wrapperId);
        if (wrapper != null && wrapper.routeHost != null && !wrapper.routeHost.isBlank()) {
            return wrapper.routeHost;
        }
        String fallback = configManager.getMaster("CloudMaster.Network.GameHost");
        if (fallback == null || fallback.isBlank()) {
            return "127.0.0.1";
        }
        return fallback.trim();
    }

    /**
     * Laeuft der Proxy auf demselben Wrapper wie das Backend, wird 127.0.0.1 eingetragen, damit das Backend
     * nur auf Loopback lauschen muss (nur der Proxy-Port ist oeffentlich). Ist explizit eine konkrete Bind-IP
     * konfiguriert, bleibt die Route-Adresse des Wrappers.
     */
    private String resolveRouteHostForProxy(ServerInstance backend, String proxyWrapperId) {
        String routeHost = resolveWrapperRouteHost(backend.wrapperId);
        if (proxyWrapperId == null || !proxyWrapperId.equals(backend.wrapperId)) {
            return routeHost;
        }
        String bind = configManager.getMaster("CloudMaster.Network.BackendBindAddress");
        String b = bind == null ? "" : bind.trim().toLowerCase(java.util.Locale.ROOT);
        boolean genericBind = b.isEmpty() || b.equals("auto") || b.equals("detect") || b.equals("0.0.0.0")
                || b.equals("localhost") || b.startsWith("127.");
        return genericBind ? "127.0.0.1" : routeHost;
    }

    private void syncBackendRouteToProxies(ServerInstance backend, boolean register) {
        if (backend == null || isProxyGroup(backend.groupName) || backend.port <= 0) {
            return;
        }
        Set<String> proxyWrapperIds = new HashSet<>();
        for (ServerInstance serverInstance : runningServers.values()) {
            if (!isProxyGroup(serverInstance.groupName)) {
                continue;
            }
            if (!"ONLINE".equalsIgnoreCase(serverInstance.status) && !"STARTING".equalsIgnoreCase(serverInstance.status)) {
                continue;
            }
            proxyWrapperIds.add(serverInstance.wrapperId);
        }
        if (proxyWrapperIds.isEmpty()) {
            return;
        }
        for (String proxyWrapperId : proxyWrapperIds) {
            WrapperConnection proxyWrapper = getWrapperById(proxyWrapperId);
            if (proxyWrapper == null) {
                continue;
            }
            Message.ServerCommand routeUpdate = new Message.ServerCommand();
            routeUpdate.command = register ? "REGISTER_BACKEND_ROUTE" : "UNREGISTER_BACKEND_ROUTE";
            routeUpdate.serverName = backend.serverName;
            routeUpdate.port = backend.port;
            routeUpdate.targetHost = resolveRouteHostForProxy(backend, proxyWrapperId);
            proxyWrapper.connection.sendTCP(routeUpdate);
        }
    }

    private void syncAllBackendRoutesToProxyWrapper(String proxyWrapperId) {
        WrapperConnection proxyWrapper = getWrapperById(proxyWrapperId);
        if (proxyWrapper == null) {
            return;
        }
        for (ServerInstance backend : runningServers.values()) {
            if (isProxyGroup(backend.groupName)) {
                continue;
            }
            if (backend.port <= 0) {
                continue;
            }
            if (!"ONLINE".equalsIgnoreCase(backend.status) && !"STARTING".equalsIgnoreCase(backend.status)) {
                continue;
            }
            Message.ServerCommand routeUpdate = new Message.ServerCommand();
            routeUpdate.command = "REGISTER_BACKEND_ROUTE";
            routeUpdate.serverName = backend.serverName;
            routeUpdate.port = backend.port;
            routeUpdate.targetHost = resolveRouteHostForProxy(backend, proxyWrapperId);
            proxyWrapper.connection.sendTCP(routeUpdate);
        }
    }

    public void syncNetworkRoutes() {
        for (ServerInstance server : runningServers.values()) {
            if (isProxyGroup(server.groupName)) {
                syncAllBackendRoutesToProxyWrapper(server.wrapperId);
            } else {
                syncBackendRouteToProxies(server, true);
            }
        }
    }

    private void startEnterpriseServices() {
        executorService.scheduleAtFixedRate(() -> {
            checkWrapperHealth();
        }, 10, 10, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            pingWrappers();
        }, 5, 5, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            checkServerHealth();
        }, 10, 10, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            autoScalingManager.evaluate();
        }, 30, 30, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            monitoringService.aggregateMetrics();
        }, 60, 60, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            clusterManager.syncClusterState();
        }, 5, 5, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            playerQueueManager.processQueue();
        }, 1, 1, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            syncActivePermissionProfiles();
        }, 60, 60, TimeUnit.SECONDS);

        executorService.scheduleAtFixedRate(() -> {
            cleanupPendingSocialRequests();
        }, 60, 60, TimeUnit.SECONDS);

        executorService.scheduleWithFixedDelay(() -> {
            try {
                crashLoopGuard.remindPausedGroups();
            } catch (Exception ignored) {
            }
        }, 60, 60, TimeUnit.SECONDS);

        executorService.scheduleWithFixedDelay(() -> {
            try {
                processDeferredStarts();
            } catch (Exception e) {
                CentralLogger.warn("Overload", "Deferred start processing failed: " + e.getMessage());
            }
        }, 5, 3, TimeUnit.SECONDS);

        int autoBackupHours = configManager.getBackupAutoIntervalHours();
        if (autoBackupHours > 0) {
            executorService.scheduleAtFixedRate(() -> {
                try {
                    backupManager.createBackup(BackupManager.SCOPE_TEMPLATES, null, null, "auto", false);
                    backupManager.pruneBackups(configManager.getBackupKeepLast());
                } catch (Exception e) {
                    CentralLogger.warn("Backup", "Automatisches Backup fehlgeschlagen: " + e.getMessage());
                }
            }, autoBackupHours, autoBackupHours, TimeUnit.HOURS);
        }

        executorService.scheduleAtFixedRate(() -> {
            int removed = playerSessionManager.cleanupExpiredSessions();
            if (removed > 0) {
                CentralLogger.info("PlayerSession", "Expired player sessions removed: " + removed);
            }
        }, 5, 5, TimeUnit.MINUTES);

        // Auto-Start configured servers after 10 seconds
        int autoStartDelay = configManager.getAutoStartDelay();
        executorService.schedule(() -> {
            autoStartServers();
        }, autoStartDelay, TimeUnit.SECONDS);

        if (configManager.isModulesEnabled()) {
            moduleManager.registerBuiltIn("CloudflareDns", "1.0", "Haelt A-Records der Proxys bei Cloudflare aktuell",
                    new de.kallifabio.cloud.module.builtin.CloudflareDnsModule());
            moduleManager.loadAll();
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Enterprise-Services gestartet (Auto-Start in " + autoStartDelay + "s)");
    }

    private void autoStartServers() {
        if (shuttingDown) {
            return;
        }
        // Prüfe ob Auto-Start aktiviert ist
        if (!configManager.isAutoStartEnabled()) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Auto-Start ist deaktiviert");
            return;
        }

        // Warte bis mindestens ein Wrapper verbunden ist
        if (connectedWrappers.isEmpty()) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Kein Wrapper verfügbar für Auto-Start - Retry in 5s");

            executorService.schedule(() -> {
                if (!shuttingDown) {
                    autoStartServers();
                }
            }, 5, TimeUnit.SECONDS);
            return;
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Starte Auto-Start für konfigurierte Server...");

        // Aus Config laden
        List<String> autoStartGroups = configManager.getAutoStartGroups();

        for (String groupConfig : autoStartGroups) {
            String[] parts = groupConfig.split(":");
            String groupName = parts[0].trim();
            int count = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 1;

            for (int i = 1; i <= count; i++) {
                String serverName = groupName + "-" + i;

                // Nur starten wenn noch nicht laeuft
                if (!runningServers.containsKey(serverName)) {
                    try {
                        startServer(serverName, groupName);

                        // Warte 2 Sekunden zwischen Starts
                        Thread.sleep(2000);
                    } catch (Exception e) {
                        ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                                ConsoleColors.getCurrentTime() + " Fehler beim Auto-Start von " +
                                serverName + ": " + e.getMessage());
                    }
                }
            }
        }

        ConsoleScreenManager.printToTerminal(ConsoleColors.GREEN + ConsoleColors.PREFIX +
                ConsoleColors.getCurrentTime() + " [OK] Auto-Start abgeschlossen");
    }

    private void checkWrapperHealth() {
        if (shuttingDown) {
            return;
        }
        long now = System.currentTimeMillis();
        connectedWrappers.values().forEach(wrapper -> {
            if (now - wrapper.lastHeartbeat > getServerHeartbeatTimeoutMs()) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                        " Wrapper " + wrapper.wrapperId + " antwortet nicht - wird als offline markiert");
                wrapper.connection.close();
            } else if (now - wrapper.lastPong > getWrapperPongTimeoutMs()) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " Wrapper " + wrapper.wrapperId +
                        " hat kein Pong gesendet - Verbindung wird geprüft");
                wrapper.connection.close();
            }
        });
    }

    private void pingWrappers() {
        if (shuttingDown) {
            return;
        }
        long now = System.currentTimeMillis();
        for (WrapperConnection wrapper : connectedWrappers.values()) {
            Message.Ping ping = new Message.Ping();
            ping.sourceId = masterId;
            ping.timestamp = now;
            wrapper.markPingSent(now);
            wrapper.connection.sendTCP(ping);
        }
    }

    private void checkServerHealth() {
        if (shuttingDown) {
            return;
        }
        long now = System.currentTimeMillis();
        for (ServerInstance server : new ArrayList<>(runningServers.values())) {
            if (restartInProgress.contains(server.serverName)
                    || stopInProgress.contains(server.serverName)
                    || isLifecycleTransitionStatus(server.status)) {
                continue;
            }
            if ("ONLINE".equals(server.status) && now - server.lastUpdate > getServerHeartbeatTimeoutMs()) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " Kein Heartbeat von " + server.serverName +
                        " seit " + ((now - server.lastUpdate) / 1000) + "s - markiere als CRASHED");
                handleServerFailure(server, true);
            } else if ("STARTING".equals(server.status) && now - server.startTime > getServerStartingTimeoutMs()) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " STARTING-Timeout bei " + server.serverName +
                        " - stoppe und starte neu");
                if (!restartInProgress.add(server.serverName)) {
                    continue;
                }
                forceStopServer(server.serverName);
                Integer preferredPort = serverPorts.getOrDefault(server.serverName, server.port);
                scheduleStartWithPortRetry(server.serverName, server.groupName, preferredPort, 1);
            }
        }
    }

    private boolean isLifecycleTransitionStatus(String status) {
        if (status == null) {
            return false;
        }
        return "QUEUED".equalsIgnoreCase(status)
                || "PREPARING".equalsIgnoreCase(status)
                || "DRAINING".equalsIgnoreCase(status)
                || "STOPPING".equalsIgnoreCase(status)
                || "OFFLINE".equalsIgnoreCase(status)
                || "FAILED".equalsIgnoreCase(status)
                || "QUARANTINED".equalsIgnoreCase(status);
    }

    private void handleServerFailure(ServerInstance server, boolean recover) {
        if (shuttingDown) {
            cleanupStoppedServer(server, false);
            return;
        }
        if (!isProxyGroup(server.groupName)) {
            syncBackendRouteToProxies(server, false);
        }
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Server-Ausfall erkannt: " + server.serverName + " - Initiiere Wiederherstellung");
        monitoringService.publishEvent("SERVER_CRASH", Map.of(
                "server", server.serverName,
                "group", server.groupName,
                "wrapper", server.wrapperId,
                "recover", recover
        ));

        // Release port
        Integer port = serverPorts.remove(server.serverName);
        if (port != null) {
            releasePort(port);
        }
        stopInProgress.remove(server.serverName);
        restartInProgress.remove(server.serverName);
        restartRetryCounts.remove(server.serverName);
        loadBalancerManager.releaseServerReservation(server.serverName);

        runningServers.remove(server.serverName);

        if (recover || server.isCritical) {
            server.markFailure(recover ? "crash/recover" : "failure");
            int failures = serverFailureCounts.merge(server.serverName, 1, Integer::sum);
            server.failureCount = failures;
            lifecycleOrchestrator.transition(server, ServerLifecycleState.FAILED, server.lastFailureReason);
            incidentReportService.createIncident(this, server, server.lastFailureReason);
            boolean groupPausedNow = crashLoopGuard.recordCrash(server.groupName, server.serverName);
            if (groupPausedNow || crashLoopGuard.isPaused(server.groupName)) {
                // Crash-Loop: keinen Ersatz starten, sonst geht die Schleife endlos weiter.
                transferPlayersFromFailedServer(server);
                return;
            }
            if (isQuarantineBlockingEnabled() && failures >= getFailureQuarantineThreshold()) {
                server.quarantined = true;
                lifecycleOrchestrator.transition(server, ServerLifecycleState.QUARANTINED,
                        "failure threshold reached: " + failures);
                eventTimelineService.publish("SERVER_QUARANTINED", "server:" + server.serverName, "CRITICAL",
                        "Server quarantined after repeated failures",
                        Map.of("server", server.serverName, "failures", failures));
                return;
            }
            transferPlayersFromFailedServer(server);
            autoScalingManager.replaceFailedServer(server);
        }
    }

    private void transferPlayersFromFailedServer(ServerInstance failedServer) {
        String fallback = loadBalancerManager.getBestServer("Lobby", "recovery-" + System.currentTimeMillis());
        if (fallback == null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Kein Fallback-Lobby-Server verfügbar für " + failedServer.serverName);
            monitoringService.publishEvent("NO_FALLBACK_SERVER", Map.of(
                    "failedServer", failedServer.serverName,
                    "group", failedServer.groupName
            ));
            return;
        }

        Map<String, String> sessions = playerSessionManager.getPlayerServerMapSnapshot();
        List<String> affectedPlayers = sessions.entrySet().stream()
                .filter(entry -> failedServer.serverName.equalsIgnoreCase(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();

        for (String playerUuid : affectedPlayers) {
            Message.PlayerTransfer transfer = new Message.PlayerTransfer();
            transfer.playerUuid = playerUuid;
            transfer.fromServer = failedServer.serverName;
            transfer.toServer = fallback;
            transfer.reason = "Server crashed";
            server.sendToAllTCP(transfer);
            playerSessionManager.assignServer(playerUuid, fallback);
        }

        monitoringService.publishEvent("CRASH_PLAYER_TRANSFER", Map.of(
                "fromServer", failedServer.serverName,
                "toServer", fallback,
                "playersTransferred", affectedPlayers.size()
        ));
    }

    private void scheduleStartWithPortRetry(String serverName, String groupName, Integer preferredPort, int attempt) {
        if (shuttingDown) {
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }
        restartRetryCounts.put(serverName, attempt);
        int retryLimit = getRestartPortRetryLimit();
        if (attempt > retryLimit) {
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Neustart von " + serverName +
                    " abgebrochen: Port bleibt belegt.");
            return;
        }

        ServerInstance current = runningServers.get(serverName);
        if (current != null && "STOPPING".equalsIgnoreCase(current.status)) {
            long backoffSeconds = Math.min(3L, attempt);
            executorService.schedule(() ->
                            scheduleStartWithPortRetry(serverName, groupName, preferredPort, attempt + 1),
                    backoffSeconds,
                    TimeUnit.SECONDS);
            return;
        }

        if (preferredPort != null && preferredPort > 0 && !isPortAvailable(preferredPort)) {
            long backoffSeconds = Math.min(5L, attempt);
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Port " + preferredPort + " ist noch belegt, Retry " +
                    attempt + "/" + retryLimit + " in " + backoffSeconds + "s");
            executorService.schedule(() ->
                            scheduleStartWithPortRetry(serverName, groupName, preferredPort, attempt + 1),
                    backoffSeconds,
                    TimeUnit.SECONDS);
            return;
        }

        startServer(serverName, groupName);
    }

    public void startServer(String serverName, String groupName) {
        if (shuttingDown) {
            return;
        }
        ServerInstance existing = runningServers.get(serverName);
        if (existing != null
                && !"OFFLINE".equalsIgnoreCase(existing.status)
                && !"FAILED".equalsIgnoreCase(existing.status)
                && !"QUARANTINED".equalsIgnoreCase(existing.status)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Start ignoriert: " + serverName +
                    " ist bereits im Status " + existing.status);
            return;
        }
        if (isQuarantineBlockingEnabled()
                && serverFailureCounts.getOrDefault(serverName, 0) >= getFailureQuarantineThreshold()) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Start blockiert: " + serverName +
                    " ist nach wiederholten Fehlern in Quarantaene");
            eventTimelineService.publish("SERVER_START_BLOCKED", "server:" + serverName, "CRITICAL",
                    "Start blocked by crash quarantine", Map.of("server", serverName, "group", groupName));
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }
        if (crashLoopGuard.isPaused(groupName)) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.RED + ConsoleColors.PREFIX +
                    ConsoleColors.getCurrentTime() + " Start blockiert: Gruppe " + groupName +
                    " ist wegen eines Crash-Loops pausiert (crashloop resume " + groupName + ")");
            eventTimelineService.publish("SERVER_START_BLOCKED", "server:" + serverName, "CRITICAL",
                    "Start blocked: group paused by crash-loop guard", Map.of("server", serverName, "group", groupName));
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }
        int requiredRam = Math.max(256, configManager.getRamForGroup(groupName));
        WrapperConnection bestWrapper = loadBalancerManager.getBestWrapperForServer(groupName);

        if (bestWrapper == null && overloadGuard.isEnabled() && canFitOnAnyWrapperEventually(requiredRam, groupName)) {
            // Wrapper sind nur gerade ausgelastet: Start zurueckstellen statt aufgeben.
            if (overloadGuard.defer(serverName, groupName)) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " Alle Wrapper ausgelastet - Start von " + serverName +
                        " wird zurueckgestellt");
            }
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }
        if (bestWrapper == null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " FEHLER: Kein verfügbarer Wrapper für Server " + serverName);
            restartInProgress.remove(serverName);
            restartRetryCounts.remove(serverName);
            return;
        }

        // Assign port for this server - MIT SERVER-NAMEN
        int assignedPort = assignPort(serverName, groupName);
        serverPorts.put(serverName, assignedPort);

        ServerInstance instance = new ServerInstance(
                serverName,
                groupName,
                bestWrapper.wrapperId,
                requiredRam
        );
        instance.port = assignedPort;
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.QUEUED, "start requested");
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.PREPARING, "wrapper selected");

        runningServers.put(serverName, instance);
        loadBalancerManager.reserveWrapperCapacity(serverName, bestWrapper.wrapperId, requiredRam);

        // Send start command to wrapper
        Message.ServerCommand command = new Message.ServerCommand();
        command.command = "START";
        command.serverName = serverName;
        command.groupName = groupName;
        command.port = assignedPort;  // Port wird jetzt korrekt gesetzt!

        bestWrapper.connection.sendTCP(command);
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.STARTING, "start command sent");
        monitoringService.publishEvent("SERVER_START", Map.of(
                "server", serverName,
                "group", groupName,
                "wrapper", bestWrapper.wrapperId,
                "port", assignedPort
        ));

        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Server " + serverName + " wird auf Wrapper " + bestWrapper.wrapperId +
                " gestartet (Port: " + assignedPort + ")");
    }

    public void stopServer(String serverName) {
        ServerInstance instance = runningServers.get(serverName);
        if (instance == null) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " FEHLER: Server " + serverName + " nicht gefunden");
            return;
        }
        if (!isProxyGroup(instance.groupName)) {
            syncBackendRouteToProxies(instance, false);
        }
        stopInProgress.add(serverName);
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.STOPPING, "graceful stop requested");
        WrapperConnection wrapper = getWrapperById(instance.wrapperId);
        if (wrapper != null) {
            Message.ServerCommand command = new Message.ServerCommand();
            command.command = "GRACEFUL_STOP";
            command.serverName = serverName;
            wrapper.connection.sendTCP(command);
            monitoringService.publishEvent("SERVER_STOP", Map.of(
                    "server", serverName,
                    "group", instance.groupName,
                    "wrapper", wrapper.wrapperId,
                    "mode", "graceful"
            ));
            instance.lastUpdate = System.currentTimeMillis();
            return;
        }
        Integer releasedPort = serverPorts.remove(serverName);
        if (releasedPort != null) {
            releasePort(releasedPort);
        }
        runningServers.remove(serverName);
        stopInProgress.remove(serverName);
        restartInProgress.remove(serverName);
        restartRetryCounts.remove(serverName);
    }

    public void forceStopServer(String serverName) {
        ServerInstance instance = runningServers.get(serverName);
        if (instance == null) {
            return;
        }
        if (!isProxyGroup(instance.groupName)) {
            syncBackendRouteToProxies(instance, false);
        }
        stopInProgress.add(serverName);
        instance.status = "STOPPING";
        instance.lastUpdate = System.currentTimeMillis();
        lifecycleOrchestrator.transition(instance, ServerLifecycleState.STOPPING, "force stop requested");
        WrapperConnection wrapper = getWrapperById(instance.wrapperId);
        if (wrapper != null) {
            Message.ServerCommand command = new Message.ServerCommand();
            command.command = "FORCE_STOP";
            command.serverName = serverName;
            wrapper.connection.sendTCP(command);
            monitoringService.publishEvent("SERVER_STOP", Map.of(
                    "server", serverName,
                    "group", instance.groupName,
                    "wrapper", wrapper.wrapperId,
                    "mode", "force"
            ));
            lifecycleOrchestrator.transition(instance, ServerLifecycleState.STOPPING, "force stop command sent");
            return;
        }
        Integer releasedPort = serverPorts.remove(serverName);
        if (releasedPort != null) {
            releasePort(releasedPort);
        }
        runningServers.remove(serverName);
        stopInProgress.remove(serverName);
        restartInProgress.remove(serverName);
        restartRetryCounts.remove(serverName);
    }

    public void restartServer(String serverName) {
        if (shuttingDown) {
            return;
        }
        ServerInstance instance = runningServers.get(serverName);
        if (instance != null) {
            if (!restartInProgress.add(serverName)) {
                ConsoleScreenManager.printToTerminal(ConsoleColors.YELLOW + ConsoleColors.PREFIX +
                        ConsoleColors.getCurrentTime() + " Neustart bereits in Arbeit: " + serverName);
                return;
            }
            String groupName = instance.groupName;
            Integer preferredPort = serverPorts.getOrDefault(serverName, instance.port);
            stopServer(serverName);
            scheduleStartWithPortRetry(serverName, groupName, preferredPort, 1);
        }
    }

    private WrapperConnection getWrapperById(String wrapperId) {
        return connectedWrappers.values().stream()
                .filter(w -> w.wrapperId.equals(wrapperId))
                .findFirst()
                .orElse(null);
    }

    public void shutdown() {
        if (shutdownCompleted) {
            return;
        }
        shuttingDown = true;
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                " Cloud-System wird heruntergefahren...");

        if (executorService != null) {
            executorService.shutdown();
            try {
                if (!executorService.awaitTermination(10, TimeUnit.SECONDS)) {
                    executorService.shutdownNow();
                }
            } catch (InterruptedException e) {
                executorService.shutdownNow();
            }
        }

        if (server != null) {
            server.stop();
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Server erfolgreich geschlossen");
        }

        if (moduleManager != null) {
            moduleManager.unloadAll();
        }
        if (dataStore != null) {
            dataStore.shutdown();
        }
        shutdownCompleted = true;
    }

    public void initiateShutdownMode() {
        shuttingDown = true;
    }

    public String detectIp() {
        try {
            InetAddress localHost = InetAddress.getLocalHost();
            return localHost.getHostAddress();
        } catch (UnknownHostException e) {
            e.printStackTrace();
            return "127.0.0.1";
        }
    }

    // Getters
    public static Master getInstance() { return instance; }
    public Integer getMasterPort() { return masterPort; }
    public Integer getMasterUdpPort() { return masterUdpPort; }
    public String getMasterHost() { return masterHost; }
    public Server getServer() { return server; }
    public Wrapper getWrapper() { return wrapper; }
    public void setWrapper(Wrapper wrapper) { this.wrapper = wrapper; }
    public ClusterManager getClusterManager() { return clusterManager; }
    public AutoScalingManager getAutoScalingManager() { return autoScalingManager; }
    public MonitoringService getMonitoringService() { return monitoringService; }
    public LoadBalancerManager getLoadBalancerManager() { return loadBalancerManager; }
    public PlayerQueueManager getPlayerQueueManager() { return playerQueueManager; }
    public EventTimelineService getEventTimelineService() { return eventTimelineService; }
    public ServerLifecycleOrchestrator getLifecycleOrchestrator() { return lifecycleOrchestrator; }
    public IncidentReportService getIncidentReportService() { return incidentReportService; }
    public BackupManager getBackupManager() { return backupManager; }
    public Map<String, ServerInstance> getRunningServers() { return runningServers; }
    public Map<Integer, WrapperConnection> getConnectedWrappers() { return connectedWrappers; }
    public String getMasterId() { return masterId; }
    public boolean isPrimaryMaster() { return isPrimaryMaster; }
    public void setPrimaryMaster(boolean primary) { this.isPrimaryMaster = primary; }
    public Set<String> getRestartInProgress() { return Set.copyOf(restartInProgress); }
    public Map<String, Integer> getRestartRetryCounts() { return new HashMap<>(restartRetryCounts); }
    public Map<String, Integer> getServerFailureCounts() { return new HashMap<>(serverFailureCounts); }

    public CrashLoopGuard getCrashLoopGuard() { return crashLoopGuard; }
    public de.kallifabio.cloud.master.backup.RemoteBackupTasks getRemoteBackupTasks() { return remoteBackupTasks; }

    /**
     * Welt-Backup eines Servers: liegt der Serverordner auf diesem Rechner, wird direkt gepackt; sonst bekommt der
     * Wrapper des Servers einen Auftrag (asynchron, Ergebnis ueber die Task-ID).
     */
    public Map<String, Object> backupWorlds(String group, String server, String wrapperId, String name) {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean local = group != null && server != null && java.nio.file.Files.isDirectory(java.nio.file.Path.of("servers", group, server));
        if (local) {
            flushWorldsOfRunningServer(server);
            result.put("mode", "local");
            result.put("backup", backupManager.createBackup(BackupManager.SCOPE_WORLDS, group, server, name, false));
            backupManager.pruneBackups(configManager.getBackupKeepLast());
            return result;
        }
        String target = wrapperId != null && !wrapperId.isBlank() ? wrapperId : findWrapperIdOfServer(server);
        if (target == null) {
            throw new IllegalArgumentException("Server directory not found on the master and no wrapper known for "
                    + server + " - pass the wrapper id");
        }
        result.put("mode", "remote");
        result.put("task", startRemoteWorldTask("BACKUP_WORLDS", target, group, server, null).toMap());
        return result;
    }

    /**
     * Laeuft der Server, wird vor dem Packen {@code save-all flush} ausgefuehrt, damit die Dateien konsistent auf der
     * Platte liegen (und eine neue Welt ihre level.dat bekommt). Nur fuer Server auf diesem Rechner moeglich.
     */
    private void flushWorldsOfRunningServer(String serverName) {
        ServerInstance instance = runningServers.get(serverName);
        if (instance == null || !"ONLINE".equalsIgnoreCase(instance.status) || isProxyGroup(instance.groupName)) {
            return;
        }
        if (ConsoleScreenManager.sendCommandToServer(serverName, "save-all flush")) {
            try {
                Thread.sleep(4000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Restore eines Worlds-Backups lokal oder (wenn der Server auf einem anderen Rechner liegt) per Wrapper-Auftrag. */
    public Map<String, Object> restoreBackup(String backupName, String wrapperId) {
        Map<String, Object> result = new LinkedHashMap<>();
        var worldTarget = backupManager.worldTarget(backupName);
        boolean remote = worldTarget.isPresent()
                && !java.nio.file.Files.isDirectory(java.nio.file.Path.of("servers", worldTarget.get()[0], worldTarget.get()[1]));
        if (!remote) {
            result.put("mode", "local");
            result.putAll(backupManager.restoreApply(backupName));
            return result;
        }
        String group = worldTarget.get()[0];
        String server = worldTarget.get()[1];
        String target = wrapperId != null && !wrapperId.isBlank() ? wrapperId : findWrapperIdOfServer(server);
        if (target == null) {
            throw new IllegalArgumentException("Server " + server + " is not on this machine and no wrapper is known - pass the wrapper id");
        }
        ServerInstance running = runningServers.get(server);
        if (running != null && !"OFFLINE".equalsIgnoreCase(running.status) && !"FAILED".equalsIgnoreCase(running.status)) {
            throw new IllegalStateException("Server " + server + " is running - stop it before restoring its world");
        }
        result.put("mode", "remote");
        result.put("task", startRemoteWorldTask("RESTORE_WORLDS", target, group, server, backupName).toMap());
        return result;
    }

    /** Welches Wrapper-ID gehoert zu diesem Server? (null = unbekannt) */
    public String findWrapperIdOfServer(String serverName) {
        ServerInstance instance = runningServers.get(serverName);
        return instance == null ? null : instance.wrapperId;
    }

    /**
     * Schickt einen Welt-Backup/-Restore-Auftrag an einen Wrapper auf einem anderen Rechner. Der Wrapper packt bzw.
     * entpackt lokal und uebertraegt das Archiv ueber die Wrapper-API des Masters.
     */
    public de.kallifabio.cloud.master.backup.RemoteBackupTasks.Task startRemoteWorldTask(
            String type, String wrapperId, String group, String server, String backupName) {
        WrapperConnection target = connectedWrappers.values().stream()
                .filter(w -> w.wrapperId.equalsIgnoreCase(wrapperId)).findFirst().orElse(null);
        if (target == null) {
            throw new IllegalArgumentException("Wrapper not connected: " + wrapperId);
        }
        var task = remoteBackupTasks.start(type, target.wrapperId, group, server, backupName);
        Message.WrapperTask message = new Message.WrapperTask();
        message.taskId = task.id;
        message.type = type;
        message.group = group;
        message.server = server;
        message.backupName = backupName;
        target.connection.sendTCP(message);
        eventTimelineService.publish("BACKUP_REMOTE_TASK", "wrapper:" + target.wrapperId, "INFO",
                type + " requested for " + group + "/" + server, Map.of("task", task.id, "wrapper", target.wrapperId));
        return task;
    }
    public OverloadGuard getOverloadGuard() { return overloadGuard; }
    public ModuleManager getModuleManager() { return moduleManager; }
    public NetworkMaintenance getNetworkMaintenance() { return networkMaintenance; }

    /** True, wenn mindestens ein gesunder, nicht drainender Wrapper den Server grundsaetzlich aufnehmen koennte. */
    private boolean canFitOnAnyWrapperEventually(int requiredRam, String groupName) {
        return connectedWrappers.values().stream()
                .anyMatch(w -> w.isHealthy()
                        && !loadBalancerManager.isWrapperDraining(w.getWrapperId())
                        && loadBalancerManager.isNodeAllowed(w, groupName)
                        && w.getMaxMemory() >= requiredRam + overloadGuard.reserveFor(w));
    }

    private boolean isServerActive(String serverName) {
        ServerInstance existing = runningServers.get(serverName);
        return existing != null && !"OFFLINE".equalsIgnoreCase(existing.status) && !"FAILED".equalsIgnoreCase(existing.status);
    }

    /** Versucht zurueckgestellte Starts erneut, sobald ein Wrapper wieder Luft hat. */
    private void processDeferredStarts() {
        if (shuttingDown || overloadGuard.pendingCount() == 0) {
            return;
        }
        for (OverloadGuard.PendingStart start : overloadGuard.due()) {
            if (isServerActive(start.serverName())) {
                overloadGuard.remove(start.serverName());
                continue;
            }
            startServer(start.serverName(), start.groupName());
            // Ist der Server jetzt unterwegs, ist der Auftrag erledigt; sonst bleibt er (mit Originalzeit) bis zum Timeout.
            if (isServerActive(start.serverName())) {
                overloadGuard.remove(start.serverName());
            }
        }
    }

    public Map<String, Object> getRecoveryState() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("crashLoop", crashLoopGuard.state());
        payload.put("overload", overloadGuard.state());
        payload.put("quarantineEnabled", configManager == null || configManager.isRecoveryQuarantineEnabled());
        payload.put("autoRestartQuarantined", configManager != null && configManager.isRecoveryAutoRestartQuarantined());
        payload.put("failureThreshold", getFailureQuarantineThreshold());
        payload.put("serverHeartbeatTimeoutMs", getServerHeartbeatTimeoutMs());
        payload.put("serverStartingTimeoutMs", getServerStartingTimeoutMs());
        payload.put("wrapperPongTimeoutMs", getWrapperPongTimeoutMs());
        payload.put("restartPortRetryLimit", getRestartPortRetryLimit());
        payload.put("restartInProgress", new ArrayList<>(restartInProgress));
        payload.put("restartRetryCounts", getRestartRetryCounts());
        payload.put("failureCounts", getServerFailureCounts());

        List<Map<String, Object>> quarantinedServers = new ArrayList<>();
        for (ServerInstance server : runningServers.values()) {
            if (server.quarantined || server.getLifecycleState() == ServerLifecycleState.QUARANTINED) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("serverName", server.serverName);
                item.put("groupName", server.groupName);
                item.put("wrapperId", server.wrapperId);
                item.put("status", server.status);
                item.put("lifecycleState", server.getLifecycleState().name());
                item.put("failureCount", server.failureCount);
                item.put("lastFailureReason", server.lastFailureReason);
                item.put("port", server.port);
                quarantinedServers.add(item);
            }
        }
        payload.put("quarantinedServers", quarantinedServers);
        return payload;
    }

    public boolean clearServerQuarantine(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return false;
        }
        serverFailureCounts.remove(serverName);
        restartRetryCounts.remove(serverName);
        restartInProgress.remove(serverName);
        ServerInstance server = runningServers.get(serverName);
        if (server != null) {
            server.quarantined = false;
            server.failureCount = 0;
            lifecycleOrchestrator.transition(server, ServerLifecycleState.OFFLINE, "quarantine cleared manually");
        }
        eventTimelineService.publish("SERVER_UNQUARANTINED", "server:" + serverName, "INFO",
                "Server quarantine cleared manually", Map.of("server", serverName));
        return true;
    }

    public int getFIRST_LOBBY_PORT() {
        return FIRST_LOBBY_PORT;
    }

    public int getFIRST_PROXY_PORT() {
        return FIRST_PROXY_PORT;
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public CloudDataStore getDataStore() {
        return dataStore;
    }

    public TemplateManager getTemplateManager() {
        return templateManager;
    }

    public PlayerSessionManager getPlayerSessionManager() {
        return playerSessionManager;
    }

    private long getServerHeartbeatTimeoutMs() {
        return configManager == null ? SERVER_HEARTBEAT_TIMEOUT_MS : configManager.getRecoveryServerHeartbeatTimeoutMs();
    }

    private long getServerStartingTimeoutMs() {
        return configManager == null ? SERVER_STARTING_TIMEOUT_MS : configManager.getRecoveryServerStartingTimeoutMs();
    }

    private long getWrapperPongTimeoutMs() {
        return configManager == null ? WRAPPER_PONG_TIMEOUT_MS : configManager.getRecoveryWrapperPongTimeoutMs();
    }

    private int getRestartPortRetryLimit() {
        return configManager == null ? RESTART_PORT_RETRY_LIMIT : configManager.getRecoveryRestartPortRetryLimit();
    }

    private int getFailureQuarantineThreshold() {
        return configManager == null ? FAILURE_QUARANTINE_THRESHOLD : configManager.getRecoveryQuarantineFailureThreshold();
    }

    private boolean isQuarantineBlockingEnabled() {
        return configManager == null
                || (configManager.isRecoveryQuarantineEnabled() && !configManager.isRecoveryAutoRestartQuarantined());
    }

    public void syncPermissionsForPlayer(String playerUuid) {
        permissionSyncService.syncPlayerPermissions(playerUuid);
    }

    public de.kallifabio.cloud.master.permissions.PermissionProfile buildPermissionProfile(String playerUuid) {
        return permissionSyncService.buildProfile(playerUuid);
    }

    public void reloadConfiguration(String trigger) {
        configManager.backupConfigs(trigger);
        configManager.reloadAllConfigs();
        autoScalingManager.reloadPolicies();
        monitoringService.reloadThresholds();
        for (String group : configManager.getAllServerGroups()) {
            templateManager.createSnapshot(group);
            templateManager.applyIncrementalBackup(group);
        }
        CentralLogger.audit("system", "config_reload", trigger);
        ConsoleScreenManager.printToTerminal(ConsoleColors.GREEN + ConsoleColors.PREFIX +
                ConsoleColors.getCurrentTime() + " Konfiguration neu geladen (" + trigger + ")");
    }

    private void ensureDefaultPermissionGroup() {
        PermissionGroup existing = dataStore.getPermissionGroup("default");
        if (existing != null) {
            return;
        }
        PermissionGroup group = new PermissionGroup("default");
        group.weight = 0;
        group.prefix = "";
        group.suffix = "";
        group.permissions = List.of("cloud.join", "cloud.queue");
        dataStore.upsertPermissionGroup(group);
    }

    private void notifyFriendsAboutLogin(String playerUuid, String serverName) {
        List<String> friends = dataStore.getFriends(playerUuid);
        for (String friend : friends) {
            Message.PlayerNotification notification = new Message.PlayerNotification();
            notification.playerUuid = friend;
            notification.type = "FRIEND_ONLINE";
            notification.message = playerUuid + " is now on " + serverName;
            notification.timestamp = System.currentTimeMillis();
            server.sendToAllTCP(notification);
        }
    }

    private String inferGroupFromServerName(String serverName) {
        if (serverName == null || !serverName.contains("-")) {
            return "Lobby";
        }
        return serverName.substring(0, serverName.indexOf('-'));
    }

    private void syncActivePermissionProfiles() {
        if (shuttingDown) {
            return;
        }
        for (String playerUuid : playerSessionManager.getPlayerServerMapSnapshot().keySet()) {
            permissionSyncService.syncPlayerPermissions(playerUuid);
        }
    }

    private void cleanupPendingSocialRequests() {
        if (shuttingDown) {
            return;
        }
        int removed = dataStore.cleanupExpiredSocialPending(System.currentTimeMillis());
        if (removed > 0) {
            ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() +
                    " Cleanup: " + removed + " abgelaufene Friend/Party Pending-Einträge entfernt");
        }
    }
}




package de.kallifabio.cloud.master.cluster;

import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.data.CloudDataStore;
import de.kallifabio.cloud.libs.console.ConsoleColors;
import de.kallifabio.cloud.libs.console.ConsoleScreenManager;
import de.kallifabio.cloud.libs.logging.CentralLogger;
import de.kallifabio.cloud.master.Master;

import javax.sql.DataSource;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Multi-Master als Aktiv/Standby: alle Master teilen sich eine SQL-Datenbank, genau einer haelt die Sperre und
 * steuert Wrapper und Server. Die anderen spiegeln Config und Templates des fuehrenden und uebernehmen, sobald
 * dessen Sperre ablaeuft. Ohne {@code Cluster.Enabled} (oder ohne SQL-Datenbank) ist dieser Master immer fuehrend.
 */
public class ClusterManager {

    private final Master master;
    private final String fallbackId;
    private final long startTime = System.currentTimeMillis();
    private LeaderElection election;
    private LeaseStore store;
    private ScheduledExecutorService timer;
    private StandbySync standbySync;
    private String nodeId;

    public ClusterManager(Master master, String masterId) {
        this.master = master;
        this.fallbackId = masterId;
        this.nodeId = masterId;
    }

    /** Liest die Cluster-Config und macht den ersten Wahlversuch, bevor der Master Server steuert. */
    public void start() {
        ConfigManager config = master.getConfigManager();
        if (!config.isClusterEnabled()) {
            return;
        }
        CloudDataStore data = master.getDataStore();
        DataSource dataSource = data.jdbcDataSource();
        if (dataSource == null) {
            CentralLogger.warn("Cluster", "Cluster braucht eine SQL-Datenbank (mysql) - laeuft als Einzel-Master");
            return;
        }
        try {
            store = new JdbcLeaseStore(dataSource, data.isMySql());
        } catch (Exception e) {
            throw new IllegalStateException("Cluster-Tabellen konnten nicht angelegt werden: " + e.getMessage(), e);
        }
        nodeId = config.getClusterNodeId(fallbackId);
        String apiUrl = config.getClusterApiUrl(master.getMasterHost());
        long ttlMs = config.getClusterLeaseTtlSeconds() * 1000L;
        election = new LeaderElection(store, nodeId, apiUrl, ttlMs, () -> System.nanoTime() / 1_000_000L);
        election.tick();
        standbySync = new StandbySync(config, this);
        log(election.isPrimary() ? "Dieser Master fuehrt (" + nodeId + ")"
                : "Standby (" + nodeId + ") - fuehrend ist " + getPrimaryMasterId() + " " + primaryApiUrl());
        if (!election.isPrimary()) {
            standbySync.syncQuietly();
        }

        timer = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "cluster-election");
            t.setDaemon(true);
            return t;
        });
        long period = Math.max(500L, ttlMs / 3);
        timer.scheduleWithFixedDelay(this::tick, period, period, TimeUnit.MILLISECONDS);
        long sync = config.getClusterSyncSeconds();
        timer.scheduleWithFixedDelay(() -> {
            if (!isPrimary()) {
                standbySync.syncQuietly();
            }
        }, sync, sync, TimeUnit.SECONDS);
    }

    private void tick() {
        try {
            LeaderElection.Change change = election.tick();
            if (change == LeaderElection.Change.BECAME_PRIMARY) {
                log("Dieser Master uebernimmt die Fuehrung");
                master.onBecamePrimary();
            } else if (change == LeaderElection.Change.BECAME_STANDBY) {
                log("Fuehrung verloren (" + (election.lastError().isEmpty() ? "ein anderer Master fuehrt" : election.lastError()) + ")");
                master.onBecameStandby();
            }
        } catch (Exception e) {
            CentralLogger.error("Cluster", "Wahl-Takt fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    public boolean isEnabled() {
        return election != null;
    }

    public boolean isPrimary() {
        return election == null || election.isPrimary();
    }

    public String nodeId() {
        return nodeId;
    }

    public String getCurrentState() {
        return election == null ? "SINGLE" : election.isPrimary() ? "PRIMARY" : "STANDBY";
    }

    public String getPrimaryMasterId() {
        if (election == null) {
            return nodeId;
        }
        LeaseStore.Lease lease = election.lease();
        return lease == null ? "" : lease.holderId();
    }

    /** API-Adresse des fuehrenden Masters (leer im Einzelbetrieb). */
    public String primaryApiUrl() {
        LeaseStore.Lease lease = election == null ? null : election.lease();
        return lease == null ? "" : lease.apiUrl();
    }

    public Map<String, ClusterNode> getClusterNodes() {
        Map<String, ClusterNode> nodes = new LinkedHashMap<>();
        if (election == null) {
            nodes.put(nodeId, new ClusterNode(nodeId, master.getMasterHost(), master.getMasterPort(), true, startTime));
            return nodes;
        }
        try {
            for (LeaseStore.Node node : store.nodes(getPrimaryMasterId())) {
                URI uri = URI.create(node.apiUrl());
                ClusterNode clusterNode = new ClusterNode(node.id(), String.valueOf(uri.getHost()), uri.getPort(),
                        node.primary(), node.id().equals(nodeId) ? startTime : System.currentTimeMillis());
                clusterNode.lastHeartbeat = System.currentTimeMillis() - node.secondsSinceSeen() * 1000L;
                nodes.put(node.id(), clusterNode);
            }
        } catch (Exception e) {
            CentralLogger.warn("Cluster", "Master-Liste nicht lesbar: " + e.getMessage());
        }
        return nodes;
    }

    /** Gibt die Fuehrung sofort ab, damit ein Standby nicht auf den Ablauf warten muss. */
    public void shutdown() {
        if (timer != null) {
            timer.shutdownNow();
        }
        if (election != null) {
            election.release();
        }
    }

    private void log(String message) {
        CentralLogger.info("Cluster", message);
        ConsoleScreenManager.printToTerminal(ConsoleColors.PREFIX + ConsoleColors.getCurrentTime() + " [Cluster] " + message);
    }
}

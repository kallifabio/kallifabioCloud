package de.kallifabio.cloud.master.cluster;

import java.util.function.LongSupplier;

/**
 * Aktiv/Standby-Wahl ueber eine befristete Sperre. Ein Master haelt sich nur so lange fuer fuehrend, wie seine
 * letzte erfolgreiche Verlaengerung weniger als zwei Drittel der Laufzeit alt ist. Damit tritt er zurueck, BEVOR ein
 * anderer die Sperre bekommen kann - auch wenn die Datenbank nicht erreichbar ist oder der Takt haengt.
 */
public final class LeaderElection {

    public enum Change { NONE, BECAME_PRIMARY, BECAME_STANDBY }

    private final LeaseStore store;
    private final String nodeId;
    private final String apiUrl;
    private final long ttlMs;
    private final LongSupplier monotonicMs;

    private volatile boolean primary;
    private volatile long renewedAt;
    private volatile LeaseStore.Lease lastSeen;
    private volatile String lastError = "";

    public LeaderElection(LeaseStore store, String nodeId, String apiUrl, long ttlMs, LongSupplier monotonicMs) {
        this.store = store;
        this.nodeId = nodeId;
        this.apiUrl = apiUrl;
        this.ttlMs = ttlMs;
        this.monotonicMs = monotonicMs;
    }

    /** Einmal pro Takt aufrufen (deutlich oefter als die Laufzeit, z.B. alle ttl/3). */
    public synchronized Change tick() {
        boolean before = primary;
        long started = monotonicMs.getAsLong();
        try {
            LeaseStore.Lease lease = store.tryAcquire(nodeId, apiUrl, ttlMs);
            lastSeen = lease;
            lastError = "";
            primary = nodeId.equals(lease.holderId());
            if (primary) {
                // Ab Beginn der Anfrage gerechnet: eine langsame Datenbank verlaengert die eigene Frist nicht.
                renewedAt = started;
            }
            store.heartbeat(nodeId, apiUrl);
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage());
            if (primary && !leaseStillSafe()) {
                primary = false;
            }
        }
        if (before == primary) {
            return Change.NONE;
        }
        return primary ? Change.BECAME_PRIMARY : Change.BECAME_STANDBY;
    }

    private boolean leaseStillSafe() {
        return monotonicMs.getAsLong() - renewedAt < ttlMs * 2 / 3;
    }

    public boolean isPrimary() {
        return primary && leaseStillSafe();
    }

    /** Inhaber laut letztem erfolgreichen Blick in die Datenbank, sonst null. */
    public LeaseStore.Lease lease() {
        return lastSeen;
    }

    public String lastError() {
        return lastError;
    }

    public synchronized void release() {
        if (primary) {
            primary = false;
            try {
                store.release(nodeId);
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
            }
        }
    }
}

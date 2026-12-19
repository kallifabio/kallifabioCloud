package de.kallifabio.cloud.master.cluster;

import java.util.List;

/** Gemeinsamer Speicher aller Master: wer gerade fuehrt (befristete Sperre) und welche Master es gibt. */
public interface LeaseStore {

    /** Stand der Fuehrungs-Sperre nach einem Versuch, sie zu bekommen oder zu verlaengern. */
    record Lease(String holderId, String apiUrl, long term) {
    }

    record Node(String id, String apiUrl, boolean primary, long secondsSinceSeen) {
    }

    /**
     * Holt oder verlaengert die Sperre atomar: erfolgreich, wenn sie frei, abgelaufen oder schon die eigene ist.
     *
     * @return den Inhaber nach dem Versuch - das muss nicht der Aufrufer sein
     */
    Lease tryAcquire(String nodeId, String apiUrl, long ttlMs) throws Exception;

    /** Gibt die Sperre sofort frei (sauberes Herunterfahren), damit ein anderer nicht auf den Ablauf warten muss. */
    void release(String nodeId) throws Exception;

    void heartbeat(String nodeId, String apiUrl) throws Exception;

    List<Node> nodes(String primaryId) throws Exception;
}

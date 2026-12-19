package de.kallifabio.cloud.wrapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Die Master, die ein Wrapper der Reihe nach probiert: der konfigurierte und danach die Eintraege aus
 * {@code CloudMaster.Network.FailoverHosts} im Format {@code host[:tcpPort[:udpPort[:apiPort]]]}. Fehlende Ports
 * gelten wie beim ersten.
 */
final class MasterEndpoints {

    record Endpoint(String host, int tcpPort, int udpPort, int apiPort) {
    }

    private static volatile Endpoint active;

    private final List<Endpoint> endpoints = new ArrayList<>();
    private int index;

    MasterEndpoints(Endpoint first, List<String> failover) {
        endpoints.add(first);
        for (String entry : failover) {
            Endpoint parsed = parse(entry, first);
            if (parsed != null && !endpoints.contains(parsed)) {
                endpoints.add(parsed);
            }
        }
    }

    static Endpoint parse(String entry, Endpoint defaults) {
        if (entry == null || entry.isBlank()) {
            return null;
        }
        String[] parts = entry.trim().split(":");
        try {
            return new Endpoint(parts[0],
                    parts.length > 1 ? Integer.parseInt(parts[1]) : defaults.tcpPort(),
                    parts.length > 2 ? Integer.parseInt(parts[2]) : defaults.udpPort(),
                    parts.length > 3 ? Integer.parseInt(parts[3]) : defaults.apiPort());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    synchronized Endpoint current() {
        return endpoints.get(index);
    }

    synchronized void next() {
        index = (index + 1) % endpoints.size();
    }

    boolean hasFailover() {
        return endpoints.size() > 1;
    }

    /** Merkt sich den Master, der die Registrierung angenommen hat (auch fuer HTTP-Aufrufe wie den Template-Abgleich). */
    synchronized void confirm() {
        active = endpoints.get(index);
    }

    /** null, solange sich noch keiner gemeldet hat. */
    static Endpoint active() {
        return active;
    }
}

package de.kallifabio.cloud.module.builtin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reine Abgleich-Logik fuer Cloudflare-DNS (ohne Netzwerk, damit sie testbar ist): vergleicht die gewuenschten
 * IPs (die Proxys, die gerade online sind) mit den vorhandenen A-Records und liefert, was angelegt oder
 * geloescht werden muss. Es werden ausschliesslich Records angefasst, die die Cloud selbst angelegt hat
 * (erkennbar am Marker im Kommentar). Fremde Records mit demselben Namen bleiben unberuehrt.
 */
final class CloudflareDnsPlanner {

    static final String MANAGED_MARKER = "kallicloud-managed";

    record Existing(String id, String content, String comment) {
        boolean managed() {
            return comment != null && comment.contains(MANAGED_MARKER);
        }
    }

    record Plan(List<String> toCreate, List<Existing> toDelete) {
        boolean isEmpty() {
            return toCreate.isEmpty() && toDelete.isEmpty();
        }
    }

    private CloudflareDnsPlanner() {
    }

    static Plan plan(Set<String> desiredIps, List<Existing> existing) {
        Set<String> alreadyPresent = new LinkedHashSet<>();
        for (Existing record : existing) {
            alreadyPresent.add(record.content());
        }
        List<String> create = new ArrayList<>();
        for (String ip : desiredIps) {
            if (!alreadyPresent.contains(ip)) {
                create.add(ip);
            }
        }
        List<Existing> delete = new ArrayList<>();
        for (Existing record : existing) {
            if (record.managed() && !desiredIps.contains(record.content())) {
                delete.add(record);
            }
        }
        return new Plan(create, delete);
    }

    /** Global routbare IPv6 (2000::/3, ohne Dokumentationsbereich 2001:db8::/32). */
    static boolean isPublicIpv6(String value) {
        if (value == null || !value.contains(":") || value.contains("%")) {
            return false;
        }
        try {
            if (!(java.net.InetAddress.getByName(value.trim()) instanceof java.net.Inet6Address address)) {
                return false;
            }
            byte[] b = address.getAddress();
            boolean globalUnicast = (b[0] & 0xE0) == 0x20;
            boolean documentation = b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == (byte) 0xb8;
            return globalUnicast && !documentation;
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    /** Oeffentlich routbare IPv4? Private/Loopback/Link-Local-Adressen duerfen nie in oeffentliches DNS. */
    static boolean isPublicIpv4(String value) {
        if (value == null) {
            return false;
        }
        String[] parts = value.trim().split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] o = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                o[i] = Integer.parseInt(parts[i]);
                if (o[i] < 0 || o[i] > 255) {
                    return false;
                }
            }
        } catch (NumberFormatException e) {
            return false;
        }
        if (o[0] == 10 || o[0] == 127 || o[0] == 0 || o[0] >= 224) {
            return false;
        }
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) {
            return false;
        }
        if (o[0] == 192 && o[1] == 168) {
            return false;
        }
        if (o[0] == 169 && o[1] == 254) {
            return false;
        }
        return !(o[0] == 100 && o[1] >= 64 && o[1] <= 127);
    }
}

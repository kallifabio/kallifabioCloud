package de.kallifabio.cloud.master;

import de.kallifabio.cloud.config.ConfigManager;
import de.kallifabio.cloud.master.events.EventTimelineService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Netzwerkweiter Wartungsmodus (Syncproxy). Alle Proxys fragen den Zustand ueber die MOTD-API ab und lassen
 * nur Spieler der Whitelist (Name oder UUID) oder mit Bypass-Permission herein. Der Zustand liegt in der
 * Master-Config und ist damit fuer alle Proxys identisch und ueberlebt Neustarts.
 */
public final class NetworkMaintenance {

    private static final String BASE = "CloudMaster.Maintenance.Network";

    private final ConfigManager config;
    private final EventTimelineService events;

    public NetworkMaintenance(ConfigManager config, EventTimelineService events) {
        this.config = config;
        this.events = events;
    }

    public boolean isEnabled() {
        return config.getMasterConfigData().getBoolean(BASE + ".Enabled", false);
    }

    public String kickMessage() {
        String value = config.getMasterConfigData().getString(BASE + ".KickMessage",
                "&cDas Netzwerk befindet sich in Wartung.\n&7Bitte versuche es spaeter erneut.");
        return value == null ? "" : value;
    }

    public List<String> whitelist() {
        return new ArrayList<>(config.getMasterConfigData().getStringList(BASE + ".Whitelist"));
    }

    public boolean isWhitelisted(String nameOrUuid) {
        if (nameOrUuid == null) {
            return false;
        }
        String needle = nameOrUuid.toLowerCase(Locale.ROOT);
        return whitelist().stream().anyMatch(entry -> entry.equalsIgnoreCase(needle));
    }

    public void setEnabled(boolean enabled, String by) {
        config.getMasterConfigData().set(BASE + ".Enabled", enabled);
        save();
        events.publish("NETWORK_MAINTENANCE", "network", enabled ? "WARNING" : "INFO",
                "Network maintenance " + (enabled ? "enabled" : "disabled"), Map.of("enabled", enabled, "by", by));
    }

    public boolean addToWhitelist(String entry) {
        List<String> list = whitelist();
        if (entry == null || entry.isBlank() || list.stream().anyMatch(e -> e.equalsIgnoreCase(entry.trim()))) {
            return false;
        }
        list.add(entry.trim());
        config.getMasterConfigData().set(BASE + ".Whitelist", list);
        save();
        return true;
    }

    public boolean removeFromWhitelist(String entry) {
        List<String> list = whitelist();
        boolean removed = list.removeIf(e -> e.equalsIgnoreCase(entry == null ? "" : entry.trim()));
        if (removed) {
            config.getMasterConfigData().set(BASE + ".Whitelist", list);
            save();
        }
        return removed;
    }

    public void setKickMessage(String message) {
        config.getMasterConfigData().set(BASE + ".KickMessage", message);
        save();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", isEnabled());
        map.put("kickMessage", kickMessage());
        map.put("whitelist", whitelist());
        return map;
    }

    private void save() {
        try {
            config.getMasterConfigData().save(config.getMasterConfigFile());
        } catch (Exception e) {
            throw new IllegalStateException("Could not save maintenance config: " + e.getMessage(), e);
        }
    }
}

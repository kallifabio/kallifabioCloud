package de.kallifabio.cloud.module.builtin;

import de.kallifabio.cloud.commands.BaseCloudCommand;
import de.kallifabio.cloud.master.Master;
import de.kallifabio.cloud.master.ServerInstance;
import de.kallifabio.cloud.master.WrapperConnection;
import de.kallifabio.cloud.module.CloudModule;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Haelt bei Cloudflare A-, AAAA- und (optional) SRV-Records auf die Proxys, die gerade online sind. Faellt ein
 * Proxy aus oder startet neu, wird sein Eintrag automatisch entfernt/hinzugefuegt. Es werden nur Records
 * veraendert, die die Cloud selbst angelegt hat.
 *
 * Config (config/CloudSystem_Config.yml):
 * <pre>
 * CloudMaster.Cloudflare.Enabled: false
 * CloudMaster.Cloudflare.ApiToken: ""     # Token mit "Zone.DNS: Edit" fuer genau diese Zone
 * CloudMaster.Cloudflare.ZoneId: ""
 * CloudMaster.Cloudflare.RecordName: "mc.example.com"
 * CloudMaster.Cloudflare.PublicIp: ""     # optional: feste IPv4, wenn Wrapper nur private Adressen melden
 * CloudMaster.Cloudflare.PublicIpv6: ""   # optional: feste IPv6
 * CloudMaster.Cloudflare.Srv.Enabled: false  # _minecraft._tcp.&lt;RecordName&gt; mit dem Port jedes Proxys
 * CloudMaster.Cloudflare.Ttl: 60
 * CloudMaster.Cloudflare.SyncSeconds: 30
 * CloudMaster.Cloudflare.ApiBase: "https://api.cloudflare.com/client/v4"
 * </pre>
 */
public final class CloudflareDnsModule extends CloudModule {

    private static final String DEFAULT_API = "https://api.cloudflare.com/client/v4";

    private volatile long lastSyncAt;
    private volatile String lastResult = "not run yet";
    private volatile Set<String> lastIps = Set.of();
    private volatile Set<Integer> lastPorts = Set.of();

    @Override
    public void onEnable() {
        context().registerCommand("cloudflare", new BaseCloudCommand() {
            @Override
            public boolean execute(String sender, String[] args) {
                if (args.length > 0 && "sync".equalsIgnoreCase(args[0])) {
                    sync();
                }
                info("Cloudflare: " + lastResult + " | IPs: " + lastIps + " | SRV-Ports: " + lastPorts);
                return true;
            }

            @Override
            public String getDescription() {
                return "Cloudflare-DNS fuer Proxys (status | sync).";
            }

            @Override
            public String getUsage() {
                return "cloudflare [status|sync]";
            }
        });
        context().registerRoute("status", request -> status());
        context().registerRoute("sync", request -> {
            // Lesende API-Keys duerfen GET; DNS aendert nur POST.
            if (!"POST".equals(request.method())) {
                throw new IllegalArgumentException("sync requires POST");
            }
            sync();
            return status();
        });
        int seconds = Math.max(10, context().getMaster().getConfigManager().getMasterConfigData()
                .getInt("CloudMaster.Cloudflare.SyncSeconds", 30));
        context().schedule(this::sync, 15, seconds, TimeUnit.SECONDS);
    }

    private Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", enabled());
        status.put("recordName", setting("RecordName"));
        status.put("srvEnabled", srvEnabled());
        status.put("lastSyncAt", lastSyncAt);
        status.put("lastResult", lastResult);
        status.put("publishedIps", lastIps);
        status.put("publishedSrvPorts", lastPorts);
        return status;
    }

    private boolean enabled() {
        return context().getMaster().getConfigManager().getMasterConfigData()
                .getBoolean("CloudMaster.Cloudflare.Enabled", false);
    }

    private boolean srvEnabled() {
        return context().getMaster().getConfigManager().getMasterConfigData()
                .getBoolean("CloudMaster.Cloudflare.Srv.Enabled", false);
    }

    private String setting(String key) {
        String value = context().getMaster().getConfigManager().getMasterConfigData()
                .getString("CloudMaster.Cloudflare." + key, "");
        return value == null ? "" : value.trim();
    }

    private synchronized void sync() {
        if (!enabled()) {
            lastResult = "disabled";
            return;
        }
        String token = setting("ApiToken");
        String zone = setting("ZoneId");
        String name = setting("RecordName");
        if (token.isEmpty() || zone.isEmpty() || name.isEmpty()) {
            lastResult = "ApiToken, ZoneId and RecordName must be set";
            return;
        }
        try {
            String api = setting("ApiBase").isEmpty() ? DEFAULT_API : setting("ApiBase");
            int ttl = context().getMaster().getConfigManager().getMasterConfigData().getInt("CloudMaster.Cloudflare.Ttl", 60);
            CloudflareDnsSync client = new CloudflareDnsSync(api, token, zone, name, ttl);

            Set<String> ipv4 = new LinkedHashSet<>();
            Set<String> ipv6 = new LinkedHashSet<>();
            Set<Integer> ports = new TreeSet<>();
            collectProxies(ipv4, ipv6, ports);

            CloudflareDnsSync.Result result = client.sync(new CloudflareDnsSync.Desired(ipv4, ipv6, ports, srvEnabled()));
            Set<String> all = new LinkedHashSet<>(ipv4);
            all.addAll(ipv6);
            lastIps = all;
            lastPorts = srvEnabled() ? ports : Set.of();
            lastResult = result.changed() ? "updated (+" + result.created() + "/-" + result.deleted() + ")" : "in sync";
            if (result.changed()) {
                context().info("DNS " + name + ": +" + result.created() + " / -" + result.deleted() + " Records");
            }
        } catch (Exception e) {
            // Der Token steht nie in der Fehlermeldung.
            lastResult = "error: " + e.getMessage();
            context().warn("Cloudflare sync failed: " + e.getMessage());
        }
        lastSyncAt = System.currentTimeMillis();
    }

    private void collectProxies(Set<String> ipv4, Set<String> ipv6, Set<Integer> ports) {
        Master master = context().getMaster();
        String fixed4 = setting("PublicIp");
        String fixed6 = setting("PublicIpv6");
        if (!fixed4.isEmpty() && !CloudflareDnsPlanner.isPublicIpv4(fixed4)) {
            throw new IllegalStateException("CloudMaster.Cloudflare.PublicIp is not a public IPv4 address");
        }
        if (!fixed6.isEmpty() && !CloudflareDnsPlanner.isPublicIpv6(fixed6)) {
            throw new IllegalStateException("CloudMaster.Cloudflare.PublicIpv6 is not a public IPv6 address");
        }
        for (ServerInstance server : master.getRunningServers().values()) {
            if (!master.isProxyGroup(server.groupName) || !"ONLINE".equalsIgnoreCase(server.status)) {
                continue;
            }
            if (server.port > 0) {
                ports.add(server.port);
            }
            if (!fixed4.isEmpty() || !fixed6.isEmpty()) {
                if (!fixed4.isEmpty()) {
                    ipv4.add(fixed4);
                }
                if (!fixed6.isEmpty()) {
                    ipv6.add(fixed6);
                }
                continue;
            }
            WrapperConnection wrapper = master.getConnectedWrappers().values().stream()
                    .filter(w -> w.wrapperId.equalsIgnoreCase(server.wrapperId)).findFirst().orElse(null);
            String host = wrapper == null ? null : wrapper.getRouteHost();
            if (CloudflareDnsPlanner.isPublicIpv4(host)) {
                ipv4.add(host.trim());
            } else if (CloudflareDnsPlanner.isPublicIpv6(host)) {
                ipv6.add(host.trim());
            } else if (host != null) {
                context().warn("Wrapper " + server.wrapperId + " meldet keine oeffentliche IP (" + host
                        + ") - setze CloudMaster.Cloudflare.PublicIp");
            }
        }
    }
}

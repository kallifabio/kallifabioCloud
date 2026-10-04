package de.kallifabio.cloud.api;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.kallifabio.cloud.data.LobbyProfileStore;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;

/**
 * Manuelles Start-Programm fuer E2E-Tests der Minecraft-Plugins: startet NUR CloudHttpServer (ohne Master)
 * mit einer SQLite-DB und festen Test-Keys. Aufruf: LobbyCloudStubMain [dbPfad] [port]
 * Standard: Port 18081, Keys e2e-admin-key-0001 / e2e-view-key-0001.
 * Benoetigt die System-Properties kalli.cloud.api.port / kalli.cloud.api.wsPort (WS-Port != 8090 waehlen).
 */
public final class LobbyCloudStubMain {

    private LobbyCloudStubMain() {
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        String db = args.length > 0 ? args[0] : "lobby-stub.db";
        if (args.length > 1) {
            System.setProperty("kalli.cloud.api.port", args[1]);
        }
        System.setProperty("kalli.cloud.api.port", System.getProperty("kalli.cloud.api.port", "18081"));
        System.setProperty("kalli.cloud.api.wsPort", System.getProperty("kalli.cloud.api.wsPort", "18090"));
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + db.replace("\\", "/"));
        hc.setMaximumPoolSize(5);
        HikariDataSource ds = new HikariDataSource(hc);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            LobbyProfileStore.createTables(s, false);
        }
        CloudHttpServer server = new CloudHttpServer();
        server.lobbyStoreOverride = new LobbyProfileStore(ds, false);
        Field fk = CloudHttpServer.class.getDeclaredField("apiKeys");
        fk.setAccessible(true);
        Field fr = CloudHttpServer.class.getDeclaredField("apiKeyRoles");
        fr.setAccessible(true);
        Map<String, String> keys = (Map<String, String>) fk.get(server);
        Map<String, String> roles = (Map<String, String>) fr.get(server);
        keys.clear();
        roles.clear();
        keys.put("admin", "e2e-admin-key-0001");
        keys.put("dashboard", "e2e-view-key-0001");
        roles.put("e2e-admin-key-0001", "ADMIN");
        roles.put("e2e-view-key-0001", "VIEWER");
        System.out.println("STUB READY port=" + server.getPort() + " db=" + db);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            ds.close();
        }));
        Thread.currentThread().join();
    }
}

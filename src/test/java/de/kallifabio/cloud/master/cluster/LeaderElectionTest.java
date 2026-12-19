package de.kallifabio.cloud.master.cluster;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Mit -Dcloud.test.mysql.url laufen dieselben Faelle gegen echtes MySQL, sonst gegen SQLite. */
class LeaderElectionTest {

    @TempDir
    Path tmp;

    private HikariDataSource ds;
    private LeaseStore store;
    private final AtomicLong clock = new AtomicLong(100_000);

    @BeforeEach
    void setUp() throws Exception {
        String mysqlUrl = System.getProperty("cloud.test.mysql.url", "");
        boolean mysql = mysqlUrl.startsWith("jdbc:mysql:");
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(mysql ? mysqlUrl : "jdbc:sqlite:" + tmp.resolve("lease.db").toString().replace("\\", "/"));
        if (mysql) {
            hc.setUsername(System.getProperty("cloud.test.mysql.user", "root"));
            hc.setPassword(System.getProperty("cloud.test.mysql.password", ""));
        }
        hc.setMaximumPoolSize(2);
        ds = new HikariDataSource(hc);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("DROP TABLE IF EXISTS cloud_lease");
            s.executeUpdate("DROP TABLE IF EXISTS cloud_masters");
        }
        store = new JdbcLeaseStore(ds, mysql);
    }

    @AfterEach
    void tearDown() {
        ds.close();
    }

    private LeaderElection node(LeaseStore s, String id, long ttl) {
        return new LeaderElection(s, id, "http://" + id + ":8081", ttl, clock::get);
    }

    @Test
    void onlyOneMasterLeadsAtATime() {
        LeaderElection a = node(store, "a", 3000);
        LeaderElection b = node(store, "b", 3000);

        assertEquals(LeaderElection.Change.BECAME_PRIMARY, a.tick());
        assertEquals(LeaderElection.Change.NONE, b.tick());
        assertTrue(a.isPrimary());
        assertFalse(b.isPrimary());
        assertEquals("a", b.lease().holderId(), "standby knows who leads");
        assertEquals("http://a:8081", b.lease().apiUrl());
    }

    @Test
    void standbyTakesOverAfterTheLeaseExpires() throws Exception {
        LeaderElection a = node(store, "a", 600);
        LeaderElection b = node(store, "b", 600);
        a.tick();
        long term = a.lease().term();

        Thread.sleep(900); // a meldet sich nicht mehr
        assertEquals(LeaderElection.Change.BECAME_PRIMARY, b.tick());
        assertEquals(term + 1, b.lease().term());
        assertEquals(LeaderElection.Change.BECAME_STANDBY, a.tick(), "the old one notices when it comes back");
    }

    @Test
    void cleanShutdownHandsOverImmediately() {
        LeaderElection a = node(store, "a", 60_000);
        LeaderElection b = node(store, "b", 60_000);
        a.tick();
        b.tick();

        a.release();
        assertFalse(a.isPrimary());
        assertEquals(LeaderElection.Change.BECAME_PRIMARY, b.tick());
    }

    @Test
    void primaryStepsDownBeforeAnotherCanTakeOverWhenTheDatabaseIsGone() {
        AtomicBoolean down = new AtomicBoolean();
        LeaseStore flaky = new LeaseStore() {
            public Lease tryAcquire(String id, String url, long ttl) throws Exception {
                if (down.get()) throw new IllegalStateException("database unreachable");
                return store.tryAcquire(id, url, ttl);
            }
            public void release(String id) throws Exception {
                store.release(id);
            }
            public void heartbeat(String id, String url) throws Exception {
                store.heartbeat(id, url);
            }
            public List<Node> nodes(String primary) throws Exception {
                return store.nodes(primary);
            }
        };
        LeaderElection a = node(flaky, "a", 3000);
        a.tick();
        down.set(true);

        clock.addAndGet(1000);
        assertEquals(LeaderElection.Change.NONE, a.tick(), "a short hiccup is tolerated");
        assertTrue(a.isPrimary());

        clock.addAndGet(1100); // 2,1 s ohne Verlaengerung: ueber zwei Drittel der 3 s
        assertFalse(a.isPrimary(), "fences itself even before the next tick");
        assertEquals(LeaderElection.Change.BECAME_STANDBY, a.tick());
    }

    @Test
    void knownMastersAreListed() throws Exception {
        node(store, "a", 3000).tick();
        node(store, "b", 3000).tick();
        var nodes = store.nodes("a");
        assertEquals(List.of("a", "b"), nodes.stream().map(LeaseStore.Node::id).toList());
        assertTrue(nodes.get(0).primary());
        assertFalse(nodes.get(1).primary());
    }
}

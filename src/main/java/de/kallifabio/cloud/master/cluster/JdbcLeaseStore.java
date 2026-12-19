package de.kallifabio.cloud.master.cluster;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Sperre in der gemeinsamen SQL-Datenbank. Die Zeit kommt immer von der Datenbank, damit abweichende Uhren der
 * Master nicht dazu fuehren, dass zwei sich fuer den Inhaber halten.
 */
public final class JdbcLeaseStore implements LeaseStore {

    private final DataSource dataSource;
    private final String now;
    private final boolean mysql;

    public JdbcLeaseStore(DataSource dataSource, boolean mysql) throws SQLException {
        this.dataSource = dataSource;
        this.mysql = mysql;
        this.now = mysql
                ? "CAST(UNIX_TIMESTAMP(NOW(3)) * 1000 AS UNSIGNED)"
                : "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)";
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS cloud_lease (name VARCHAR(32) PRIMARY KEY, "
                    + "holder VARCHAR(64) NOT NULL, api_url VARCHAR(255) NOT NULL, expires_at BIGINT NOT NULL, term BIGINT NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS cloud_masters (id VARCHAR(64) PRIMARY KEY, "
                    + "api_url VARCHAR(255) NOT NULL, last_seen BIGINT NOT NULL)");
        }
    }

    @Override
    public Lease tryAcquire(String nodeId, String apiUrl, long ttlMs) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            // Reihenfolge wichtig: MySQL wertet SET von links nach rechts aus, "term" braucht den alten Inhaber.
            try (PreparedStatement ps = c.prepareStatement("UPDATE cloud_lease SET term = CASE WHEN holder = ? THEN term ELSE term + 1 END, "
                    + "holder = ?, api_url = ?, expires_at = " + now + " + ? WHERE name = 'primary' AND (holder = ? OR expires_at < " + now + ")")) {
                ps.setString(1, nodeId);
                ps.setString(2, nodeId);
                ps.setString(3, apiUrl);
                ps.setLong(4, ttlMs);
                ps.setString(5, nodeId);
                if (ps.executeUpdate() == 0) {
                    insertIfAbsent(c, nodeId, apiUrl, ttlMs);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT holder, api_url, term FROM cloud_lease WHERE name = 'primary'");
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("lease row missing");
                }
                return new Lease(rs.getString(1), rs.getString(2), rs.getLong(3));
            }
        }
    }

    private void insertIfAbsent(Connection c, String nodeId, String apiUrl, long ttlMs) throws SQLException {
        String insert = (mysql ? "INSERT IGNORE" : "INSERT OR IGNORE")
                + " INTO cloud_lease (name, holder, api_url, expires_at, term) VALUES ('primary', ?, ?, " + now + " + ?, 1)";
        try (PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setString(1, nodeId);
            ps.setString(2, apiUrl);
            ps.setLong(3, ttlMs);
            ps.executeUpdate();
        }
    }

    @Override
    public void release(String nodeId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE cloud_lease SET expires_at = 0 WHERE holder = ?")) {
            ps.setString(1, nodeId);
            ps.executeUpdate();
        }
    }

    @Override
    public void heartbeat(String nodeId, String apiUrl) throws SQLException {
        String sql = "INSERT INTO cloud_masters (id, api_url, last_seen) VALUES (?, ?, " + now + ") "
                + (mysql ? "ON DUPLICATE KEY UPDATE api_url = VALUES(api_url), last_seen = VALUES(last_seen)"
                : "ON CONFLICT(id) DO UPDATE SET api_url = excluded.api_url, last_seen = excluded.last_seen");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, nodeId);
            ps.setString(2, apiUrl);
            ps.executeUpdate();
        }
    }

    @Override
    public List<Node> nodes(String primaryId) throws SQLException {
        List<Node> nodes = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, api_url, (" + now + " - last_seen) / 1000 FROM cloud_masters WHERE last_seen > " + now + " - 3600000 ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                nodes.add(new Node(rs.getString(1), rs.getString(2), rs.getString(1).equals(primaryId), rs.getLong(3)));
            }
        }
        return nodes;
    }
}

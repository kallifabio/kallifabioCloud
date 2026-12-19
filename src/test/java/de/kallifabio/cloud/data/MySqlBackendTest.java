package de.kallifabio.cloud.data;

import de.kallifabio.cloud.master.permissions.PermissionGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Laeuft nur gegen eine echte MySQL-Datenbank:
 * {@code mvnw test -Dtest=MySqlBackendTest -Dcloud.test.mysql.url=jdbc:mysql://127.0.0.1:3306/cloudtest -Dcloud.test.mysql.user=root}
 * ACHTUNG: leert alle Cloud-Tabellen dieser Datenbank - nie auf eine echte Datenbank zeigen lassen.
 */
@EnabledIfSystemProperty(named = "cloud.test.mysql.url", matches = "jdbc:mysql:.*")
class MySqlBackendTest {

    private static final List<String> TABLES = List.of("player_data", "queue_entries", "friends", "party_members",
            "permission_groups", "player_permission_groups", "temp_permissions", "friend_requests", "party_invites",
            "punishments", "clans", "clan_invites");

    private static CloudDataStore open() throws Exception {
        CloudDataStore store = new CloudDataStore();
        store.initializeJdbc(CloudDataStore.BackendType.MYSQL, System.getProperty("cloud.test.mysql.url"),
                System.getProperty("cloud.test.mysql.user", "root"), System.getProperty("cloud.test.mysql.password", ""));
        return store;
    }

    @Test
    void everyTableIsCreatedAndEveryOperationRoundTrips() throws Exception {
        CloudDataStore store = open();
        try (Connection c = store.jdbc().getConnection(); Statement s = c.createStatement()) {
            for (String table : TABLES) {
                s.executeUpdate("DELETE FROM " + table); // wirft, wenn die Tabelle nicht angelegt werden konnte
            }
        }
        String a = UUID.randomUUID().toString();
        String b = UUID.randomUUID().toString();

        PlayerData data = new PlayerData(a);
        data.coins = 250;
        data.stats.put("kills", 7);
        data.lastServer = "Lobby-1";
        store.savePlayerData(data);
        data.coins = 300;
        store.savePlayerData(data);
        assertEquals(300, store.getPlayerData(a).coins);
        assertEquals(7, store.getPlayerData(a).stats.get("kills"));

        store.saveQueueEntry(new QueueEntry(a, "Alex", "Lobby", 1, 10L));
        assertEquals(1, store.loadQueueEntries("Lobby").size());
        store.removeQueueEntry("Lobby", a);
        assertTrue(store.loadQueueEntries("Lobby").isEmpty());

        store.setFriends(a, List.of(b));
        assertEquals(List.of(b), store.getFriends(a));
        store.setPartyMembers("party-1", a, List.of(a, b));
        assertEquals(a, store.getPartyLeader("party-1"));
        assertEquals("party-1", store.getPartyIdForPlayer(b));
        assertEquals(2, store.getPartyMembers("party-1").size());

        PermissionGroup group = new PermissionGroup("admin");
        group.weight = 100;
        group.prefix = "&4[Admin] ";
        group.suffix = "";
        group.permissions = List.of("cloud.*", "x".repeat(100));
        store.upsertPermissionGroup(group);
        store.upsertPermissionGroup(group);
        assertEquals(100, store.getPermissionGroup("admin").weight);
        store.assignPermissionGroup(a, "admin");
        assertEquals("admin", store.getPermissionGroupsForPlayer(a).get(0).name);
        store.setTempPermission(a, "cloud.vip.bypass", System.currentTimeMillis() + 60_000);
        assertEquals(List.of("cloud.vip.bypass"), store.getActiveTempPermissions(a));

        store.createFriendRequest(a, b, System.currentTimeMillis() + 60_000);
        assertEquals(a, store.consumeFriendRequest(b));
        store.createPartyInvite("party-1", a, b, System.currentTimeMillis() + 60_000);
        assertEquals("party-1", store.consumePartyInvite(b));

        PunishmentData ban = new PunishmentData();
        ban.id = "tempban-1";
        ban.targetUuid = a;
        ban.type = "TEMPBAN";
        ban.reason = "Test ".repeat(500);
        ban.createdAt = System.currentTimeMillis();
        store.upsertPunishment(ban);
        assertEquals(1, store.getPunishments(a, true).size());
        assertEquals(1, store.deactivatePunishmentsForTarget(a, "BAN"), "unban must lift a TEMPBAN");
        assertTrue(store.getPunishments(a, true).isEmpty());

        ClanData clan = new ClanData();
        clan.name = "Testclan";
        clan.tag = "TC";
        clan.ownerUuid = a;
        clan.createdAt = System.currentTimeMillis();
        clan.members.add(b);
        store.upsertClan(clan);
        store.upsertClan(clan);
        assertEquals(1, store.getClans().size());
        assertEquals(List.of(b), store.getClan("Testclan").members);
        assertTrue(store.deleteClan("Testclan"));

        assertNotNull(store.getLobbyStore(), "lobby tables must exist on MySQL too");
        store.shutdown();

        // zweiter Start auf bestehenden Tabellen
        CloudDataStore again = open();
        assertEquals(300, again.getPlayerData(a).coins);
        again.shutdown();
    }
}

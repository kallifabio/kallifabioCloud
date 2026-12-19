package de.kallifabio.cloud.master.player;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ProxyRelayServiceTest {

    private final AtomicLong clock = new AtomicLong(1_000);
    private final ProxyRelayService relay = new ProxyRelayService(clock::get);

    @Test
    void deliversOnlyToOnlinePlayersAndOnlyOnce() {
        relay.seen("A", "Alex", "Lobby-1");
        List<String> delivered = relay.send(List.of("A", "B"), "MSG", "hi", "B", "Bea", Map.of());
        assertEquals(List.of("A"), delivered);

        assertEquals(List.of(), relay.claim(List.of("C")), "another proxy gets nothing");
        List<ProxyRelayService.Message> messages = relay.claim(List.of("a"));
        assertEquals(1, messages.size());
        assertEquals("hi", messages.get(0).text());
        assertTrue(relay.claim(List.of("A")).isEmpty());
    }

    @Test
    void presenceAndMessagesExpire() {
        relay.seen("A", "Alex", "Lobby-1");
        relay.send(List.of("A"), "MSG", "old", "B", "Bea", Map.of());
        clock.addAndGet(ProxyRelayService.MESSAGE_TTL_MS + 1);
        assertTrue(relay.claim(List.of("A")).isEmpty());
        assertFalse(relay.isOnline("A"));
        assertTrue(relay.byName("alex").isEmpty());
        assertTrue(relay.online().isEmpty());
    }

    @Test
    void findsPlayersByNameAndLimitsTheQueue() {
        relay.seen("A", "Alex", "Lobby-2");
        assertEquals("Lobby-2", relay.byName("ALEX").orElseThrow().server());
        for (int i = 0; i < ProxyRelayService.MAX_QUEUED_PER_PLAYER + 5; i++) {
            relay.send(List.of("A"), "MSG", "m" + i, "B", "Bea", Map.of());
        }
        List<ProxyRelayService.Message> messages = relay.claim(List.of("A"));
        assertEquals(ProxyRelayService.MAX_QUEUED_PER_PLAYER, messages.size());
        assertEquals("m5", messages.get(0).text(), "oldest are dropped first");
    }
}

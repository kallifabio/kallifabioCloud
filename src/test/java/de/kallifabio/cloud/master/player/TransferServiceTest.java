package de.kallifabio.cloud.master.player;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class TransferServiceTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final TransferService transfers = new TransferService(now::get);

    @Test
    void onlyTheProxyThatHasThePlayerGetsTheTransfer() {
        transfers.request("AAAA-1", "Lobby-2", "Queue");

        assertTrue(transfers.claim(List.of("bbbb-2")).isEmpty(), "other proxy must not consume it");
        var claimed = transfers.claim(List.of("aaaa-1"));
        assertEquals(1, claimed.size());
        assertEquals("Lobby-2", claimed.get(0).targetServer());
        assertTrue(transfers.claim(List.of("aaaa-1")).isEmpty(), "claimed only once");
    }

    @Test
    void theNewestRequestWins() {
        transfers.request("a", "Lobby-1", "x");
        transfers.request("a", "Lobby-3", "y");
        assertEquals("Lobby-3", transfers.claim(List.of("a")).get(0).targetServer());
    }

    @Test
    void oldRequestsExpire() {
        transfers.request("a", "Lobby-1", "x");
        now.addAndGet(TransferService.TTL_MS + 1);
        assertTrue(transfers.claim(List.of("a")).isEmpty());
        assertEquals(0, transfers.pendingCount());
    }

    @Test
    void blankInputIsIgnored() {
        transfers.request("", "Lobby-1", "x");
        transfers.request("a", " ", "x");
        assertEquals(0, transfers.pendingCount());
        assertTrue(transfers.claim(null).isEmpty());
    }
}

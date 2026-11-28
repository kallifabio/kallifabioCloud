package de.kallifabio.cloud.master.overload;

import de.kallifabio.cloud.master.ServerInstance;
import de.kallifabio.cloud.master.WrapperConnection;
import de.kallifabio.cloud.master.events.EventTimelineService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OverloadGuardTest {

    private static OverloadGuard.Settings settings(boolean enabled, double cpu, int reserve, int starts, int timeout) {
        return new OverloadGuard.Settings() {
            public boolean enabled() { return enabled; }
            public double maxCpuPercent() { return cpu; }
            public int reserveRamMb() { return reserve; }
            public int maxConcurrentStarts() { return starts; }
            public int deferTimeoutSeconds() { return timeout; }
        };
    }

    private static WrapperConnection wrapper(int maxMb, double cpu) {
        WrapperConnection w = new WrapperConnection("w1", null, "host", "host", maxMb, maxMb);
        w.updateHeartbeat(maxMb, cpu, 0);
        return w;
    }

    private static ServerInstance server(String name, String status) {
        ServerInstance s = new ServerInstance(name, "Lobby", "w1", 1024);
        s.status = status;
        return s;
    }

    @Test
    void acceptsWhenCpuRamAndStartsAreFine() {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), new EventTimelineService());
        assertTrue(guard.canAccept(wrapper(16384, 20), 8000, 1024, List.of()));
    }

    @Test
    void wrapperThatRejectedAStartIsAvoidedForAWhile() {
        var guard = new OverloadGuard(settings(true, 85, 0, 2, 300), new EventTimelineService());
        WrapperConnection w = wrapper(16384, 10);
        assertTrue(guard.canAccept(w, 8000, 1024, List.of()));

        guard.markWrapperRejected("w1", 60_000L);
        assertFalse(guard.canAccept(w, 8000, 1024, List.of()));

        guard.markWrapperRejected("w1", -1L); // abgelaufen
        assertTrue(guard.canAccept(w, 8000, 1024, List.of()));
    }

    @Test
    void rejectsWhenCpuTooHigh() {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), new EventTimelineService());
        assertFalse(guard.canAccept(wrapper(16384, 90), 8000, 1024, List.of()));
    }

    @Test
    void keepsReserveRamFree() {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), new EventTimelineService());
        // 1024 benoetigt + 512 Reserve = 1536 -> 1500 frei reicht nicht, 1536 schon
        assertFalse(guard.canAccept(wrapper(16384, 10), 1500, 1024, List.of()));
        assertTrue(guard.canAccept(wrapper(16384, 10), 1536, 1024, List.of()));
    }

    @Test
    void limitsConcurrentStartsPerWrapper() {
        var guard = new OverloadGuard(settings(true, 85, 0, 2, 300), new EventTimelineService());
        List<ServerInstance> servers = new ArrayList<>(List.of(server("a", "STARTING"), server("b", "PREPARING"), server("c", "ONLINE")));
        assertFalse(guard.canAccept(wrapper(16384, 10), 8000, 1024, servers));
        servers.remove(0);
        assertTrue(guard.canAccept(wrapper(16384, 10), 8000, 1024, servers));
    }

    @Test
    void reserveIsCappedOnTinyWrappers() {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), new EventTimelineService());
        // 1500 MB Wrapper: Reserve nur 1500/8 = 187 statt 512, sonst waere ein 1-GB-Server nie startbar
        assertEquals(187, guard.reserveFor(wrapper(1500, 0)));
        assertEquals(512, guard.reserveFor(wrapper(16384, 0)));
    }

    @Test
    void disabledGuardFallsBackToPlainCapacityCheck() {
        var guard = new OverloadGuard(settings(false, 85, 512, 1, 300), new EventTimelineService());
        assertTrue(guard.canAccept(wrapper(16384, 90), 1024, 1024, List.of(server("a", "STARTING"), server("b", "STARTING"))));
        assertFalse(guard.canAccept(wrapper(16384, 99), 8000, 1024, List.of()));
    }

    @Test
    void deferredStartsAreDeduplicatedAndExpire() throws Exception {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 0), new EventTimelineService());
        assertTrue(guard.defer("Lobby-2", "Lobby"));
        assertFalse(guard.defer("lobby-2", "Lobby"), "same server must not be queued twice");
        assertEquals(1, guard.pendingCount());

        Thread.sleep(20);
        assertTrue(guard.due().isEmpty(), "timeout 0s: entry expires instead of being retried");
        assertEquals(0, guard.pendingCount());
    }

    @Test
    void retriedStartKeepsItsOriginalWaitingTimeAndEmitsNoNewEvent() {
        // Regression aus dem Test mit echten Servern: jeder Wiederholungsversuch hat ein neues Event erzeugt und die Wartezeit zurueckgesetzt.
        var events = new EventTimelineService();
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), events);
        guard.defer("Lobby-4", "Lobby");
        long firstEnqueued = guard.due().get(0).enqueuedAt();

        for (int attempt = 0; attempt < 5; attempt++) {
            guard.due();
            assertFalse(guard.defer("Lobby-4", "Lobby"), "already waiting");
        }

        assertEquals(1, guard.pendingCount());
        assertEquals(firstEnqueued, guard.due().get(0).enqueuedAt());
        assertEquals(1, events.recent(100, "SERVER_START_DEFERRED", null).size());
        assertTrue(guard.remove("lobby-4"));
        assertEquals(0, guard.pendingCount());
    }

    @Test
    void deferredStartsAreReturnedInOrder() {
        var guard = new OverloadGuard(settings(true, 85, 512, 2, 300), new EventTimelineService());
        guard.defer("Lobby-2", "Lobby");
        guard.defer("Lobby-3", "Lobby");

        var due = guard.due();
        assertEquals(List.of("Lobby-2", "Lobby-3"), due.stream().map(OverloadGuard.PendingStart::serverName).toList());
    }
}

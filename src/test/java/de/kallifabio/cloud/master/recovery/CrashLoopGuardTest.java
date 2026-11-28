package de.kallifabio.cloud.master.recovery;

import de.kallifabio.cloud.master.events.EventTimelineService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Ohne ConfigManager gelten die Standardwerte: 4 Abstuerze in 300 s pausieren die Gruppe. */
class CrashLoopGuardTest {

    private final EventTimelineService events = new EventTimelineService();
    private final CrashLoopGuard guard = new CrashLoopGuard(null, events);

    @Test
    void pausesGroupOnlyAtThreshold() {
        // Jeder Ersatzserver hat einen neuen Namen - genau deshalb zaehlt die Gruppe, nicht der Server.
        assertFalse(guard.recordCrash("Bedwars", "Bedwars-replacement-1"));
        assertFalse(guard.recordCrash("Bedwars", "Bedwars-replacement-2"));
        assertFalse(guard.recordCrash("Bedwars", "Bedwars-replacement-3"));
        assertFalse(guard.isPaused("Bedwars"));

        assertTrue(guard.recordCrash("Bedwars", "Bedwars-replacement-4"));
        assertTrue(guard.isPaused("Bedwars"));
        assertTrue(guard.isPaused("bedwars"), "group names are case-insensitive");
    }

    @Test
    void otherGroupsAreNotAffected() {
        for (int i = 0; i < 4; i++) {
            guard.recordCrash("Bedwars", "b-" + i);
        }
        assertTrue(guard.isPaused("Bedwars"));
        assertFalse(guard.isPaused("Lobby"));
    }

    @Test
    void pausingIsReportedOnlyOnce() {
        for (int i = 0; i < 4; i++) {
            guard.recordCrash("Bedwars", "b-" + i);
        }
        assertFalse(guard.recordCrash("Bedwars", "b-5"), "already paused: no second event");
        long pausedEvents = events.recent(100, "GROUP_CRASH_LOOP_PAUSED", null).size();
        assertEquals(1, pausedEvents);
    }

    @Test
    void resumeClearsPauseAndCounter() {
        for (int i = 0; i < 4; i++) {
            guard.recordCrash("Bedwars", "b-" + i);
        }
        assertTrue(guard.resume("Bedwars", "test"));
        assertFalse(guard.isPaused("Bedwars"));
        assertFalse(guard.resume("Bedwars", "again"), "second resume has nothing to do");
        // Zaehler wurde zurueckgesetzt: erst 4 neue Abstuerze pausieren wieder
        assertFalse(guard.recordCrash("Bedwars", "x-1"));
    }

    @Test
    void notifiesWhenGroupGetsPaused() {
        java.util.List<String> sent = new java.util.ArrayList<>();
        var notified = new CrashLoopGuard(null, events, (component, id, message) -> sent.add(id + ": " + message));
        for (int i = 0; i < 3; i++) {
            notified.recordCrash("Bedwars", "b-" + i);
        }
        assertTrue(sent.isEmpty(), "no alert below the threshold");
        notified.recordCrash("Bedwars", "b-3");
        assertEquals(1, sent.size());
        assertTrue(sent.get(0).contains("crashloop resume Bedwars"));
        notified.remindPausedGroups();
        assertEquals(1, sent.size(), "reminder is rate limited to every 10 minutes");
    }

    @Test
    void totalsSurviveResumeForMetrics() {
        for (int i = 0; i < 4; i++) {
            guard.recordCrash("Bedwars", "b-" + i);
        }
        guard.resume("Bedwars", "test");
        assertEquals(4L, guard.totalsByGroup().get("Bedwars"));
    }
}

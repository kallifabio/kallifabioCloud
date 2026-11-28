package de.kallifabio.cloud.master.backup;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteBackupTasksTest {

    private final RemoteBackupTasks tasks = new RemoteBackupTasks();

    @Test
    void restoreTaskKnowsItsBackupFromTheStart() {
        // Regression: der Download-Endpunkt vergleicht den Namen mit dem Task; war er leer, wurde jeder Restore abgelehnt.
        var task = tasks.start("RESTORE_WORLDS", "w1", "Lobby", "Lobby-1", "b.zip");
        assertEquals("b.zip", task.backupName);
        assertEquals("b.zip", task.toMap().get("backupName"));
    }

    @Test
    void completeIsFinalAndFirstResultWins() {
        var task = tasks.start("BACKUP_WORLDS", "w1", "Lobby", "Lobby-1", null);
        assertTrue(tasks.isRunning(task.id));

        tasks.complete(task.id, true, "stored", "x.zip");
        tasks.complete(task.id, false, "late failure", null);

        assertEquals("DONE", task.status);
        assertEquals("x.zip", task.backupName);
        assertFalse(tasks.isRunning(task.id));
    }

    @Test
    void unknownTaskIsIgnored() {
        tasks.complete("nope", true, "x", null);
        assertNull(tasks.find("nope"));
        assertNull(tasks.find(null));
    }
}

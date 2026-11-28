package de.kallifabio.cloud.wrapper;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HostMemoryTest {

    @Test
    void parsesMemAvailableFromProcMeminfo() {
        List<String> meminfo = List.of(
                "MemTotal:       16384000 kB",
                "MemFree:          200000 kB",
                "MemAvailable:    8192000 kB",
                "Buffers:          100000 kB");
        assertEquals(8000, HostMemory.parseMemAvailableMb(meminfo));
    }

    @Test
    void missingOrBrokenMemAvailableIsUnknown() {
        assertEquals(-1, HostMemory.parseMemAvailableMb(List.of("MemTotal: 1 kB")));
        assertEquals(-1, HostMemory.parseMemAvailableMb(List.of("MemAvailable: lots kB")));
        assertEquals(-1, HostMemory.parseMemAvailableMb(List.of()));
    }

    @Test
    void startNeedsReservePlusHalfTheServerHeap() {
        // 2048 MB Server + 256 MB Reserve -> mindestens 256 + 1024 = 1280 MB muessen wirklich frei sein
        assertFalse(HostMemory.canStart(1279, 2048, 256));
        assertTrue(HostMemory.canStart(1280, 2048, 256));
    }

    @Test
    void unknownFreeMemoryNeverBlocksAStart() {
        assertTrue(HostMemory.canStart(-1, 16384, 4096));
    }
}

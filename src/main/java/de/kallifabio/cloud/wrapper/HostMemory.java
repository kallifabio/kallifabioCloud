package de.kallifabio.cloud.wrapper;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Tatsaechlich frei verfuegbarer Arbeitsspeicher des Wrapper-Rechners. Die Heartbeat-Zahl der Wrapper
 * ({@code maxMemory - zugewiesen}) kennt nur, was die Cloud selbst vergeben hat; Fremdprozesse oder Server,
 * die mehr als ihr Limit verbrauchen, sieht erst diese Messung.
 */
final class HostMemory {

    private HostMemory() {
    }

    /** MemAvailable aus /proc/meminfo (Linux) in MB, sonst das, was das Betriebssystem als frei meldet. -1 = unbekannt. */
    static long availableMb() {
        Path meminfo = Path.of("/proc/meminfo");
        if (Files.isReadable(meminfo)) {
            try {
                long mb = parseMemAvailableMb(Files.readAllLines(meminfo));
                if (mb >= 0) {
                    return mb;
                }
            } catch (IOException ignored) {
            }
        }
        try {
            Object os = ManagementFactory.getOperatingSystemMXBean();
            for (String method : new String[]{"getFreeMemorySize", "getFreePhysicalMemorySize"}) {
                try {
                    Object value = os.getClass().getMethod(method).invoke(os);
                    if (value instanceof Number number && number.longValue() > 0) {
                        return number.longValue() / 1024 / 1024;
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    static long parseMemAvailableMb(List<String> lines) {
        for (String line : lines) {
            if (line.startsWith("MemAvailable:")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        return Long.parseLong(parts[1]) / 1024;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return -1L;
    }

    /**
     * Darf ein Server mit {@code requiredMb} Heap jetzt starten? Verlangt {@code minFreeMb} Reserve plus die Haelfte
     * des Server-RAM (ein frisch gestarteter JVM belegt anfangs nicht den vollen Heap). Unbekannter freier RAM
     * (-1) blockiert nie.
     */
    static boolean canStart(long availableMb, long requiredMb, long minFreeMb) {
        if (availableMb < 0) {
            return true;
        }
        return availableMb >= minFreeMb + requiredMb / 2;
    }
}

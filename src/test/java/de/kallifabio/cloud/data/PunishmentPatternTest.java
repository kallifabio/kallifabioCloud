package de.kallifabio.cloud.data;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PunishmentPatternTest {

    @Test
    void unbanAlsoCoversTemporaryBans() {
        assertEquals("%BAN", CloudDataStore.punishmentPattern("BAN"));
        assertEquals("%MUTE", CloudDataStore.punishmentPattern("mute"));
        assertEquals("TEMP%", CloudDataStore.punishmentPattern("TEMP%"), "explicit patterns stay as they are");
    }
}

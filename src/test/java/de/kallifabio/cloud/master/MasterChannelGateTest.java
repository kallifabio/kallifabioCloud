package de.kallifabio.cloud.master;

import de.kallifabio.cloud.libs.Message;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MasterChannelGateTest {

    @Test
    void onlyRegistrationIsAcceptedFromUnknownConnections() {
        assertTrue(Master.isAllowedFrom(false, new Message.WrapperRegister()));
        assertFalse(Master.isAllowedFrom(false, new Message.ServerCommand()));
        assertFalse(Master.isAllowedFrom(false, new Message.ConfigUpdate()));
        assertFalse(Master.isAllowedFrom(false, new Message.ClusterSync()));
        assertFalse(Master.isAllowedFrom(false, new Message.PlayerJoinRequest()));
        assertFalse(Master.isAllowedFrom(false, new Message.ServerStatusMessage()));
    }

    @Test
    void registeredWrappersMaySendAnything() {
        assertTrue(Master.isAllowedFrom(true, new Message.ServerCommand()));
    }
}

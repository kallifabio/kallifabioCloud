package de.kallifabio.cloud.pluginapi.enforcer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExplicitDenyTest {

    @Test
    void aDenyForOneServerIsNotJustAMissingGrant() {
        List<String> perms = List.of("cloud.server.*.join", "-cloud.server.vip.join");
        assertTrue(CloudPermissionEnforcerEngine.explicitlyDenied(perms, "cloud.server.vip.join"));
        assertTrue(CloudPermissionEnforcerEngine.explicitlyDenied(perms, "cloud.server.VIP.join"));
        assertFalse(CloudPermissionEnforcerEngine.explicitlyDenied(perms, "cloud.server.lobby.join"));
    }

    @Test
    void prefixDeniesCount() {
        assertTrue(CloudPermissionEnforcerEngine.explicitlyDenied(List.of("-cloud.server.*"), "cloud.server.vip.join"));
        assertFalse(CloudPermissionEnforcerEngine.explicitlyDenied(null, "x"));
    }
}

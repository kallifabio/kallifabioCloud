package de.kallifabio.cloud.wrapper;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MasterEndpointsTest {

    private final MasterEndpoints.Endpoint first = new MasterEndpoints.Endpoint("a", 54555, 54777, 8081);

    @Test
    void rotatesThroughFailoverHostsWithDefaultPorts() {
        MasterEndpoints endpoints = new MasterEndpoints(first, List.of("b", "c:1:2:3", "", "bad:x", "a"));
        assertTrue(endpoints.hasFailover());
        assertEquals(first, endpoints.current());
        endpoints.next();
        assertEquals(new MasterEndpoints.Endpoint("b", 54555, 54777, 8081), endpoints.current());
        endpoints.next();
        assertEquals(new MasterEndpoints.Endpoint("c", 1, 2, 3), endpoints.current());
        endpoints.next();
        assertEquals(first, endpoints.current(), "invalid and duplicate entries are ignored");
    }

    @Test
    void singleMasterHasNoFailover() {
        assertFalse(new MasterEndpoints(first, List.of()).hasFailover());
    }
}

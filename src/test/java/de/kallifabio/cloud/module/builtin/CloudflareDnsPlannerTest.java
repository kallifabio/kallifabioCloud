package de.kallifabio.cloud.module.builtin;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CloudflareDnsPlannerTest {

    private static CloudflareDnsPlanner.Existing managed(String id, String ip) {
        return new CloudflareDnsPlanner.Existing(id, ip, "kallicloud-managed");
    }

    @Test
    void createsMissingAndRemovesOnlyManagedStaleRecords() {
        var plan = CloudflareDnsPlanner.plan(Set.of("1.1.1.1", "2.2.2.2"),
                List.of(managed("a", "1.1.1.1"), managed("b", "9.9.9.9"),
                        new CloudflareDnsPlanner.Existing("c", "8.8.8.8", "someone elses record")));

        assertEquals(List.of("2.2.2.2"), plan.toCreate());
        assertEquals(1, plan.toDelete().size());
        assertEquals("b", plan.toDelete().get(0).id());
    }

    @Test
    void noChangeWhenInSync() {
        assertTrue(CloudflareDnsPlanner.plan(Set.of("1.1.1.1"), List.of(managed("a", "1.1.1.1"))).isEmpty());
    }

    @Test
    void foreignRecordWithSameIpIsNotRecreated() {
        var plan = CloudflareDnsPlanner.plan(Set.of("8.8.8.8"),
                List.of(new CloudflareDnsPlanner.Existing("c", "8.8.8.8", "")));
        assertTrue(plan.isEmpty());
    }

    @Test
    void rejectsPrivateAndInvalidAddresses() {
        for (String bad : List.of("10.0.0.5", "192.168.1.2", "172.16.0.1", "172.31.255.1", "127.0.0.1", "169.254.1.1",
                "100.64.0.1", "224.0.0.1", "0.0.0.0", "300.1.1.1", "abc", "1.2.3", "", "auto")) {
            assertFalse(CloudflareDnsPlanner.isPublicIpv4(bad), bad);
        }
        for (String good : List.of("8.8.8.8", "172.32.0.1", "172.15.0.1", "203.0.113.7", "100.63.0.1")) {
            assertTrue(CloudflareDnsPlanner.isPublicIpv4(good), good);
        }
        assertFalse(CloudflareDnsPlanner.isPublicIpv4(null));
    }
}

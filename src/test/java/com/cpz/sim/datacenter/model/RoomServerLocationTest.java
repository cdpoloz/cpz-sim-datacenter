package com.cpz.sim.datacenter.model;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class RoomServerLocationTest {

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void shouldRejectNullRoom() {
        ServerLocation server = new ServerLocation("C01", "R01", "S01");
        assertThrows(NullPointerException.class, () -> new RoomServerLocation(null, server));
    }

    @Test
    void shouldRejectNullServer() {
        assertThrows(NullPointerException.class, () -> new RoomServerLocation(ROOM_01, null));
    }

    @Test
    void shouldPreserveComponentsExactly() {
        ServerLocation server = new ServerLocation("C01", "R01", "S01");
        RoomServerLocation location = new RoomServerLocation(ROOM_01, server);
        assertEquals(ROOM_01, location.room());
        assertEquals(server, location.server());
    }

    @Test
    void shouldUseStructuralEqualityAndHash() {
        RoomServerLocation first =
                new RoomServerLocation(new RoomCode("ROOM-01"), new ServerLocation("C01", "R01", "S01"));
        RoomServerLocation second =
                new RoomServerLocation(new RoomCode("ROOM-01"), new ServerLocation("C01", "R01", "S01"));
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    void shouldResolveTheSameMapEntryForSeparatelyCreatedInstances() {
        Map<RoomServerLocation, String> servers = new HashMap<>();
        servers.put(new RoomServerLocation(new RoomCode("ROOM-01"), new ServerLocation("C01", "R01", "S01")), "first");
        assertEquals("first",
                servers.get(new RoomServerLocation(new RoomCode("ROOM-01"), new ServerLocation("C01", "R01", "S01"))));
        assertEquals(1, servers.size());
    }

    @Test
    void shouldKeepTheSameLocalServerDistinctAcrossRooms() {
        ServerLocation localFirst = new ServerLocation("C01", "R01", "S01");
        ServerLocation localSecond = new ServerLocation("C01", "R01", "S01");
        assertEquals(localFirst, localSecond);
        assertEquals("C01-R01-S01", localFirst.code());
        assertEquals("C01-R01-S01", localSecond.code());

        RoomServerLocation first = new RoomServerLocation(ROOM_01, localFirst);
        RoomServerLocation second = new RoomServerLocation(ROOM_02, localSecond);
        assertNotEquals(first, second);
    }

    @Test
    void shouldCoexistInMapsWithoutOverwriting() {
        Map<RoomServerLocation, String> servers = new HashMap<>();
        servers.put(new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01")), "first");
        servers.put(new RoomServerLocation(ROOM_02, new ServerLocation("C01", "R01", "S01")), "second");
        assertEquals(2, servers.size());
        assertEquals("first", servers.get(new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"))));
        assertEquals("second", servers.get(new RoomServerLocation(ROOM_02, new ServerLocation("C01", "R01", "S01"))));
    }

    @Test
    void shouldCoexistInSetsWithoutCollapsing() {
        Set<RoomServerLocation> servers = new HashSet<>();
        assertTrue(servers.add(new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"))));
        assertTrue(servers.add(new RoomServerLocation(ROOM_02, new ServerLocation("C01", "R01", "S01"))));
        assertEquals(2, servers.size());
    }

    @Test
    void shouldDistinguishColumnAndRackCodeInsideTheSameRoom() {
        RoomServerLocation reference = new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"));
        assertNotEquals(reference, new RoomServerLocation(ROOM_01, new ServerLocation("C02", "R01", "S01")));
        assertNotEquals(reference, new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R02", "S01")));
    }

    @Test
    void shouldDistinguishSlotWhileKeepingTheSameRoomRack() {
        RoomServerLocation first = new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"));
        RoomServerLocation second = new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S02"));
        assertNotEquals(first, second);
        assertEquals(first.rackLocation(), second.rackLocation());
    }

    @Test
    void shouldResolveRackLocationPreservingTheRoom() {
        RoomServerLocation location = new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"));
        assertEquals(new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01")), location.rackLocation());
        assertEquals(ROOM_01, location.rackLocation().room());
        assertEquals(new RackLocation("C01", "R01"), location.rackLocation().rack());
    }

    @Test
    void shouldResolveDistinctRackLocationsAcrossRooms() {
        RoomServerLocation first = new RoomServerLocation(ROOM_01, new ServerLocation("C01", "R01", "S01"));
        RoomServerLocation second = new RoomServerLocation(ROOM_02, new ServerLocation("C01", "R01", "S01"));
        assertNotEquals(first.rackLocation(), second.rackLocation());
        assertEquals(first.server().rackLocation(), second.server().rackLocation());
    }

    @Test
    void shouldKeepTextuallyCollidingServersDistinctInsideTheSameRoom() {
        ServerLocation hyphenatedColumn = new ServerLocation("A-B", "C", "S01");
        ServerLocation hyphenatedRackCode = new ServerLocation("A", "B-C", "S01");
        assertEquals(hyphenatedColumn.code(), hyphenatedRackCode.code());
        assertNotEquals(hyphenatedColumn, hyphenatedRackCode);

        RoomServerLocation first = new RoomServerLocation(ROOM_01, hyphenatedColumn);
        RoomServerLocation second = new RoomServerLocation(ROOM_01, hyphenatedRackCode);
        assertNotEquals(first, second);
        assertNotEquals(first.rackLocation(), second.rackLocation());

        Map<RoomServerLocation, String> servers = new HashMap<>();
        servers.put(first, "hyphenated column");
        servers.put(second, "hyphenated rack code");
        assertEquals(2, servers.size());
        assertEquals("hyphenated column", servers.get(first));
        assertEquals("hyphenated rack code", servers.get(second));
    }
}

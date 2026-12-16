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
class RoomRackLocationTest {

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void shouldRejectNullRoom() {
        RackLocation rack = new RackLocation("C01", "R01");
        assertThrows(NullPointerException.class, () -> new RoomRackLocation(null, rack));
    }

    @Test
    void shouldRejectNullRack() {
        assertThrows(NullPointerException.class, () -> new RoomRackLocation(ROOM_01, null));
    }

    @Test
    void shouldPreserveComponentsExactly() {
        RackLocation rack = new RackLocation("C01", "R01");
        RoomRackLocation location = new RoomRackLocation(ROOM_01, rack);
        assertEquals(ROOM_01, location.room());
        assertEquals(rack, location.rack());
    }

    @Test
    void shouldUseStructuralEqualityAndHash() {
        RoomRackLocation first = new RoomRackLocation(new RoomCode("ROOM-01"), new RackLocation("C01", "R01"));
        RoomRackLocation second = new RoomRackLocation(new RoomCode("ROOM-01"), new RackLocation("C01", "R01"));
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    void shouldResolveTheSameMapEntryForSeparatelyCreatedInstances() {
        Map<RoomRackLocation, String> racks = new HashMap<>();
        racks.put(new RoomRackLocation(new RoomCode("ROOM-01"), new RackLocation("C01", "R01")), "first");
        assertEquals("first", racks.get(new RoomRackLocation(new RoomCode("ROOM-01"), new RackLocation("C01", "R01"))));
        assertEquals(1, racks.size());
    }

    @Test
    void shouldKeepTheSameLocalRackDistinctAcrossRooms() {
        RackLocation localFirst = new RackLocation("C01", "R01");
        RackLocation localSecond = new RackLocation("C01", "R01");
        assertEquals(localFirst, localSecond);

        RoomRackLocation first = new RoomRackLocation(ROOM_01, localFirst);
        RoomRackLocation second = new RoomRackLocation(ROOM_02, localSecond);
        assertNotEquals(first, second);
    }

    @Test
    void shouldCoexistInMapsWithoutOverwriting() {
        Map<RoomRackLocation, String> racks = new HashMap<>();
        racks.put(new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01")), "first");
        racks.put(new RoomRackLocation(ROOM_02, new RackLocation("C01", "R01")), "second");
        assertEquals(2, racks.size());
        assertEquals("first", racks.get(new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01"))));
        assertEquals("second", racks.get(new RoomRackLocation(ROOM_02, new RackLocation("C01", "R01"))));
    }

    @Test
    void shouldCoexistInSetsWithoutCollapsing() {
        Set<RoomRackLocation> racks = new HashSet<>();
        assertTrue(racks.add(new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01"))));
        assertTrue(racks.add(new RoomRackLocation(ROOM_02, new RackLocation("C01", "R01"))));
        assertEquals(2, racks.size());
    }

    @Test
    void shouldDistinguishColumnAndRackCodeInsideTheSameRoom() {
        RoomRackLocation reference = new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01"));
        assertNotEquals(reference, new RoomRackLocation(ROOM_01, new RackLocation("C02", "R01")));
        assertNotEquals(reference, new RoomRackLocation(ROOM_01, new RackLocation("C01", "R02")));
    }

    @Test
    void shouldKeepTextuallyCollidingRacksDistinctInsideTheSameRoom() {
        RackLocation hyphenatedColumn = new RackLocation("A-B", "C");
        RackLocation hyphenatedRackCode = new RackLocation("A", "B-C");
        assertEquals(hyphenatedColumn.code(), hyphenatedRackCode.code());
        assertNotEquals(hyphenatedColumn, hyphenatedRackCode);

        RoomRackLocation first = new RoomRackLocation(ROOM_01, hyphenatedColumn);
        RoomRackLocation second = new RoomRackLocation(ROOM_01, hyphenatedRackCode);
        assertNotEquals(first, second);

        Map<RoomRackLocation, String> racks = new HashMap<>();
        racks.put(first, "hyphenated column");
        racks.put(second, "hyphenated rack code");
        assertEquals(2, racks.size());
        assertEquals("hyphenated column", racks.get(first));
        assertEquals("hyphenated rack code", racks.get(second));
    }
}

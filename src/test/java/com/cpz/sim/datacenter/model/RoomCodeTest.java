package com.cpz.sim.datacenter.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author CPZ
 */
class RoomCodeTest {

    @Test
    void shouldRejectNullValue() {
        assertThrows(NullPointerException.class, () -> new RoomCode(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   ", "\t", " \t ", "\n", "\r\n"})
    void shouldRejectBlankValue(String value) {
        assertThrows(IllegalArgumentException.class, () -> new RoomCode(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROOM-01", "room-01", "A", "1", "SALA PRINCIPAL", " ROOM-01 ", "R-O-O-M", "ROOM_01"})
    void shouldPreserveValidValueExactly(String value) {
        assertEquals(value, new RoomCode(value).value());
    }

    @Test
    void shouldDistinguishCase() {
        assertNotEquals(new RoomCode("ROOM-01"), new RoomCode("room-01"));
    }

    @Test
    void shouldNotTrimSurroundingWhitespace() {
        assertNotEquals(new RoomCode("ROOM-01"), new RoomCode(" ROOM-01"));
        assertNotEquals(new RoomCode("ROOM-01"), new RoomCode("ROOM-01 "));
    }

    @Test
    void shouldUseStructuralEqualityAndHash() {
        RoomCode first = new RoomCode("ROOM-01");
        RoomCode second = new RoomCode("ROOM-01");
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    void shouldResolveTheSameMapEntryForSeparatelyCreatedInstances() {
        Map<RoomCode, String> rooms = new HashMap<>();
        rooms.put(new RoomCode("ROOM-01"), "main");
        assertEquals("main", rooms.get(new RoomCode("ROOM-01")));
        assertEquals(1, rooms.size());
    }
}

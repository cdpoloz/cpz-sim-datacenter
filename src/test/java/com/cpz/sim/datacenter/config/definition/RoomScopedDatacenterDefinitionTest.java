package com.cpz.sim.datacenter.config.definition;

import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author CPZ
 */
class RoomScopedDatacenterDefinitionTest {

    @Test
    void shouldDeriveRoomCodeFromLayoutMetadata() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Site", "ROOM-A", "Main");
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
        assertEquals(new RoomCode("ROOM-A"), room.roomCode());
    }

    @Test
    void shouldKeepTheSuppliedDefinitionInstance() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Site", "ROOM-A", "Main");
        assertSame(definition, new RoomScopedDatacenterDefinition(definition).definition());
    }

    @Test
    void shouldRejectNullDefinition() {
        assertThrows(NullPointerException.class, () -> new RoomScopedDatacenterDefinition(null));
    }

    @Test
    void shouldRejectMissingLayout() {
        DatacenterDefinition definition = new DatacenterDefinition("Site", null,
                RoomDefinitionFixtures.serverModels(), RoomDefinitionFixtures.servers());
        assertThrows(NullPointerException.class, () -> new RoomScopedDatacenterDefinition(definition));
    }

    @Test
    void shouldRejectMissingRoomMetadata() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withoutRoom("Site");
        assertThrows(NullPointerException.class, () -> new RoomScopedDatacenterDefinition(definition));
    }

    @Test
    void shouldRejectNullRoomCode() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Site", null, "Main");
        assertThrows(NullPointerException.class, () -> new RoomScopedDatacenterDefinition(definition));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   ", "\t", " \t "})
    void shouldRejectBlankRoomCode(String code) {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Site", code, "Main");
        assertThrows(IllegalArgumentException.class, () -> new RoomScopedDatacenterDefinition(definition));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROOM-01", "room-01", "A", "1", "SALA PRINCIPAL", " ROOM-01 ", "ROOM_01"})
    void shouldPreserveTheDeclaredCodeExactly(String code) {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Site", code, "Main");
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
        assertEquals(code, room.roomCode().value());
        assertEquals(new RoomCode(code), room.roomCode());
    }

    @Test
    void shouldDistinguishRoomCodeCase() {
        RoomScopedDatacenterDefinition upper =
                new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode("Site", "ROOM-A", "Main"));
        RoomScopedDatacenterDefinition lower =
                new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode("Site", "room-a", "Main"));
        assertNotEquals(upper.roomCode(), lower.roomCode());
    }

    @Test
    void shouldIgnoreRoomNameForIdentity() {
        RoomScopedDatacenterDefinition first =
                new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode("Site", "ROOM-A", "Main"));
        RoomScopedDatacenterDefinition second =
                new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode("Other", "ROOM-A", "Spare"));
        assertEquals(first.roomCode(), second.roomCode());
    }

    @Test
    void shouldReturnEqualCodesOnRepeatedCalls() {
        RoomScopedDatacenterDefinition room =
                new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode("Site", "ROOM-A", "Main"));
        assertEquals(room.roomCode(), room.roomCode());
        assertEquals(room.roomCode().hashCode(), room.roomCode().hashCode());
    }
}

package com.cpz.sim.datacenter.config.definition;

import com.cpz.sim.datacenter.health.ServerAlertPolicy;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class DatacenterSiteDefinitionTest {

    private static RoomScopedDatacenterDefinition room(String code) {
        return room(code, "Definition " + code);
    }

    private static RoomScopedDatacenterDefinition room(String code, String name) {
        return new RoomScopedDatacenterDefinition(RoomDefinitionFixtures.withRoomCode(name, code, "Room " + code));
    }

    @Test
    void shouldBuildSiteWithOneRoom() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", List.of(room("ROOM-A")));
        assertEquals("Site", site.name());
        assertEquals(1, site.roomCount());
        assertEquals(new RoomCode("ROOM-A"), site.rooms().getFirst().roomCode());
    }

    @Test
    void shouldBuildSiteWithSeveralRoomsAndPreserveDeclarationOrder() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(room("ROOM-Z"), room("ROOM-A"), room("ROOM-M")));
        assertEquals(3, site.roomCount());
        assertEquals(List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A"), new RoomCode("ROOM-M")),
                site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
    }

    @Test
    void shouldFindRoomByExactCode() {
        RoomScopedDatacenterDefinition second = room("ROOM-B");
        DatacenterSiteDefinition site =
                new DatacenterSiteDefinition("Site", List.of(room("ROOM-A"), second, room("ROOM-C")));
        assertEquals(Optional.of(second), site.findRoom(new RoomCode("ROOM-B")));
    }

    @Test
    void shouldReturnEmptyForUnknownRoom() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", List.of(room("ROOM-A")));
        assertEquals(Optional.empty(), site.findRoom(new RoomCode("ROOM-B")));
        assertEquals(Optional.empty(), site.findRoom(new RoomCode("room-a")));
    }

    @Test
    void shouldRejectNullLookup() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", List.of(room("ROOM-A")));
        assertThrows(NullPointerException.class, () -> site.findRoom(null));
    }

    @Test
    void shouldRejectNullName() {
        List<RoomScopedDatacenterDefinition> rooms = List.of(room("ROOM-A"));
        assertThrows(NullPointerException.class, () -> new DatacenterSiteDefinition(null, rooms));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   ", "\t", " \t "})
    void shouldRejectBlankName(String name) {
        List<RoomScopedDatacenterDefinition> rooms = List.of(room("ROOM-A"));
        assertThrows(IllegalArgumentException.class, () -> new DatacenterSiteDefinition(name, rooms));
    }

    @Test
    void shouldRejectNullRoomList() {
        assertThrows(NullPointerException.class, () -> new DatacenterSiteDefinition("Site", null));
    }

    @Test
    void shouldRejectEmptyRoomList() {
        List<RoomScopedDatacenterDefinition> rooms = List.of();
        assertThrows(IllegalArgumentException.class, () -> new DatacenterSiteDefinition("Site", rooms));
    }

    @Test
    void shouldRejectNullRoomElement() {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        rooms.add(room("ROOM-A"));
        rooms.add(null);
        assertThrows(NullPointerException.class, () -> new DatacenterSiteDefinition("Site", rooms));
    }

    @Test
    void shouldRejectDuplicatedRoomCodeEvenWithDifferentDefinitionNames() {
        List<RoomScopedDatacenterDefinition> rooms =
                List.of(room("ROOM-A", "First definition"), room("ROOM-A", "Second definition"));
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> new DatacenterSiteDefinition("Site", rooms));
        assertTrue(failure.getMessage().contains("ROOM-A"), failure.getMessage());
        assertTrue(failure.getMessage().contains("rooms[1]"), failure.getMessage());
    }

    @Test
    void shouldAcceptRoomCodesDifferingOnlyInCase() {
        DatacenterSiteDefinition site =
                new DatacenterSiteDefinition("Site", List.of(room("ROOM-A"), room("room-a")));
        assertEquals(2, site.roomCount());
        assertTrue(site.findRoom(new RoomCode("ROOM-A")).isPresent());
        assertTrue(site.findRoom(new RoomCode("room-a")).isPresent());
    }

    @Test
    void shouldAllowDistinctRoomsToRepeatTheSameLocalLocations() {
        DatacenterSiteDefinition site =
                new DatacenterSiteDefinition("Site", List.of(room("ROOM-A"), room("ROOM-B")));
        DatacenterLayoutDefinition first = site.rooms().get(0).definition().layout();
        DatacenterLayoutDefinition second = site.rooms().get(1).definition().layout();

        assertEquals(first.racks().getFirst().code(), second.racks().getFirst().code());
        assertEquals(first.racks().getFirst().column(), second.racks().getFirst().column());
        assertEquals(first.racks().getFirst().slots(), second.racks().getFirst().slots());
        assertEquals(first.hotAisles().getFirst().code(), second.hotAisles().getFirst().code());

        ServerDefinition firstServer = site.rooms().get(0).definition().servers().getFirst();
        ServerDefinition secondServer = site.rooms().get(1).definition().servers().getFirst();
        assertEquals(firstServer.column(), secondServer.column());
        assertEquals(firstServer.rackCode(), secondServer.rackCode());
        assertEquals(firstServer.slot(), secondServer.slot());
    }

    @Test
    void shouldNotReflectLaterChangesToTheSuppliedList() {
        List<RoomScopedDatacenterDefinition> supplied = new ArrayList<>();
        supplied.add(room("ROOM-A"));
        supplied.add(room("ROOM-B"));
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", supplied);

        supplied.add(room("ROOM-C"));
        supplied.set(0, room("ROOM-D"));
        supplied.clear();

        assertEquals(2, site.roomCount());
        assertEquals(List.of(new RoomCode("ROOM-A"), new RoomCode("ROOM-B")),
                site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
    }

    @Test
    void shouldExposeAnUnmodifiableRoomList() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", List.of(room("ROOM-A")));
        List<RoomScopedDatacenterDefinition> exposed = site.rooms();
        RoomScopedDatacenterDefinition extra = room("ROOM-B");
        assertThrows(UnsupportedOperationException.class, () -> exposed.add(extra));
        assertThrows(UnsupportedOperationException.class, () -> exposed.set(0, extra));
        assertThrows(UnsupportedOperationException.class, exposed::clear);
    }

    @Test
    void shouldAdaptDefinitionThatAlreadyDeclaresItsRoomCode() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Legacy site", "ROOM-A", "Main");
        DatacenterSiteDefinition site = DatacenterSiteDefinition.fromSingleRoom(definition);

        assertEquals("Legacy site", site.name());
        assertEquals(1, site.roomCount());
        assertEquals(new RoomCode("ROOM-A"), site.rooms().getFirst().roomCode());
        assertSame(definition, site.rooms().getFirst().definition());
        assertEquals("Main", site.rooms().getFirst().definition().layout().room().name());
    }

    @Test
    void shouldAdaptDefinitionWithoutRoomMetadataUsingTheFallbackCode() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withoutRoom("Legacy site");
        DatacenterSiteDefinition site = DatacenterSiteDefinition.fromSingleRoom(definition);

        RoomScopedDatacenterDefinition room = site.rooms().getFirst();
        assertEquals(new RoomCode("ROOM-01"), room.roomCode());
        assertEquals("ROOM-01", room.definition().layout().room().code());
        assertEquals("Legacy site", room.definition().layout().room().name());
    }

    @Test
    void shouldAdaptDefinitionWithNullRoomCodePreservingTheRoomName() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Legacy site", null, "Main");
        DatacenterSiteDefinition site = DatacenterSiteDefinition.fromSingleRoom(definition);

        RoomScopedDatacenterDefinition room = site.rooms().getFirst();
        assertEquals(new RoomCode("ROOM-01"), room.roomCode());
        assertEquals("ROOM-01", room.definition().layout().room().code());
        assertEquals("Main", room.definition().layout().room().name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   ", "\t", " \t "})
    void shouldRejectBlankRoomCodeOnAdaptation(String code) {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Legacy site", code, "Main");
        assertThrows(IllegalArgumentException.class, () -> DatacenterSiteDefinition.fromSingleRoom(definition));
    }

    @Test
    void shouldRejectNullDefinitionOnAdaptation() {
        assertThrows(NullPointerException.class, () -> DatacenterSiteDefinition.fromSingleRoom(null));
    }

    @Test
    void shouldRejectMissingLayoutOnAdaptation() {
        DatacenterDefinition definition = new DatacenterDefinition("Legacy site", null,
                RoomDefinitionFixtures.serverModels(), RoomDefinitionFixtures.servers());
        assertThrows(NullPointerException.class, () -> DatacenterSiteDefinition.fromSingleRoom(definition));
    }

    @Test
    void shouldKeepRoomCodeConsistentWithMetadataAfterAdaptation() {
        for (DatacenterDefinition definition : List.of(
                RoomDefinitionFixtures.withRoomCode("Legacy site", "ROOM-A", "Main"),
                RoomDefinitionFixtures.withRoomCode("Legacy site", null, "Main"),
                RoomDefinitionFixtures.withoutRoom("Legacy site"))) {
            RoomScopedDatacenterDefinition room =
                    DatacenterSiteDefinition.fromSingleRoom(definition).rooms().getFirst();
            assertEquals(room.definition().layout().room().code(), room.roomCode().value());
        }
    }

    @Test
    void shouldNotModifyTheSuppliedDefinitionWhenApplyingTheFallback() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withRoomCode("Legacy site", null, "Main");
        DatacenterSiteDefinition site = DatacenterSiteDefinition.fromSingleRoom(definition);

        assertNotNull(definition.layout().room());
        assertNull(definition.layout().room().code());
        assertEquals("Main", definition.layout().room().name());
        assertEquals("ROOM-01", site.rooms().getFirst().definition().layout().room().code());
    }

    @Test
    void shouldPreserveEveryOtherComponentWhenApplyingTheFallback() {
        DatacenterDefinition definition =
                RoomDefinitionFixtures.fullyPopulated("Legacy site", new RoomDefinition(null, "Main"));
        DatacenterDefinition adapted =
                DatacenterSiteDefinition.fromSingleRoom(definition).rooms().getFirst().definition();

        assertEquals("ROOM-01", adapted.layout().room().code());
        assertEquals(definition.name(), adapted.name());
        assertEquals(definition.layout().hotAisles(), adapted.layout().hotAisles());
        assertEquals(definition.layout().racks(), adapted.layout().racks());
        assertEquals(definition.serverModels(), adapted.serverModels());
        assertEquals(definition.servers(), adapted.servers());
        assertEquals(definition.temperature(), adapted.temperature());
        assertEquals(definition.health(), adapted.health());
        assertEquals(definition.cooling(), adapted.cooling());
        assertEquals(definition.roomAirTemperature(), adapted.roomAirTemperature());
        assertEquals(definition.rackCooling(), adapted.rackCooling());
        assertEquals(definition.alertPolicy(), adapted.alertPolicy());
        assertEquals(definition.dataInputMode(), adapted.dataInputMode());
        assertEquals(definition.powerInputGranularity(), adapted.powerInputGranularity());
        assertEquals(definition.temperatureInputGranularity(), adapted.temperatureInputGranularity());
    }

    @Test
    void shouldPreserveNonDefaultOptionalValuesLiterally() {
        DatacenterDefinition definition =
                RoomDefinitionFixtures.fullyPopulated("Legacy site", new RoomDefinition(null, "Main"));
        DatacenterDefinition adapted =
                DatacenterSiteDefinition.fromSingleRoom(definition).rooms().getFirst().definition();

        // Values differ from every default, so a dropped component cannot pass unnoticed.
        assertEquals(DatacenterDataInputMode.POWER_DRIVEN, adapted.dataInputMode());
        assertEquals(PowerInputGranularity.RACK, adapted.powerInputGranularity());
        assertEquals(TemperatureInputGranularity.AISLE, adapted.temperatureInputGranularity());
        assertEquals(new ServerAlertPolicy(false), adapted.alertPolicy());
        assertEquals(21.5, adapted.temperature().ambientTemperatureCelsius());
        assertEquals(0.91, adapted.health().utilization().alertAtOrAbove());
        assertEquals(81.0, adapted.health().criticalTemperatureCelsius().alertAtOrAbove());
        assertEquals("ZONE-01", adapted.cooling().zones().getFirst().code());
        assertEquals(19.5, adapted.cooling().options().initialInletAirTemperatureCelsius());
        assertEquals(23.5, adapted.roomAirTemperature().initialTemperatureCelsius());
        assertEquals(1.3, adapted.rackCooling().airDensityKilogramsPerCubicMeter());
    }

    @Test
    void shouldNotApplyTheFallbackOnTheStrictPathForASingleRoom() {
        DatacenterDefinition definition = RoomDefinitionFixtures.withoutRoom("Site");
        assertThrows(NullPointerException.class,
                () -> new DatacenterSiteDefinition("Site", List.of(new RoomScopedDatacenterDefinition(definition))));
    }

}

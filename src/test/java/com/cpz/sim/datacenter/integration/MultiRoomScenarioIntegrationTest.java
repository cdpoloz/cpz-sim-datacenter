package com.cpz.sim.datacenter.integration;

import com.cpz.sim.datacenter.config.DatacenterConfigException;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.config.validation.DatacenterSiteConfigValidator;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.RoomRackLocation;
import com.cpz.sim.datacenter.model.RoomServerLocation;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration over the distributed multi-room reference scenario.
 *
 * <p>The file is read from the backend repository root through the public API only, so the suite
 * needs no companion UI, no personal path, no network and no extra copy of the configuration.
 *
 * @author CPZ
 */
class MultiRoomScenarioIntegrationTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    private static DatacenterSiteDefinition site;

    @BeforeAll
    static void loadScenario() {
        site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static DatacenterDefinition room(RoomCode code) {
        return site.findRoom(code).orElseThrow().definition();
    }

    private static int capacity(DatacenterDefinition definition) {
        int slots = 0;
        for (RackDefinition rack : definition.layout().racks())
            slots += rack.hasSlots() ? rack.slots().size() : rack.slotCount();
        return slots;
    }

    private static long distinctColumns(DatacenterDefinition definition) {
        return definition.layout().racks().stream().map(RackDefinition::column).distinct().count();
    }

    private static long distinctRows(DatacenterDefinition definition) {
        return definition.layout().racks().stream().map(RackDefinition::row).distinct().count();
    }

    // Loading, order and validation

    @Test
    void shouldLoadTheScenarioAsASiteOfTwoRoomsInOrder() {
        assertEquals("CPZ Multi-Room Datacenter", site.name());
        assertEquals(2, site.roomCount());
        assertEquals(List.of(ROOM_01, ROOM_02),
                site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
    }

    @Test
    void shouldAgreeBetweenRoomCountAndLookups() {
        assertEquals(site.roomCount(), site.rooms().size());
        for (RoomScopedDatacenterDefinition scoped : site.rooms())
            assertEquals(Optional.of(scoped), site.findRoom(scoped.roomCode()));
        assertEquals(Optional.empty(), site.findRoom(new RoomCode("ROOM-03")));
        assertEquals(Optional.empty(), site.findRoom(new RoomCode("room-01")));
    }

    @Test
    void shouldValidateTheWholeSiteWithoutErrors() {
        assertDoesNotThrow(() -> new DatacenterSiteConfigValidator().validate(site));
    }

    // Per-room counts of the documented table

    @Test
    void shouldMatchTheDocumentedCountsOfRoom01() {
        DatacenterDefinition room = room(ROOM_01);
        assertEquals("Main Room", room.layout().room().name());
        assertEquals(8, distinctColumns(room));
        assertEquals(12, distinctRows(room));
        assertEquals(96, room.layout().racks().size());
        assertEquals(1152, capacity(room));
        assertEquals(843, room.servers().size());
        assertEquals(5, room.layout().hotAisles().size());
        assertEquals(39, room.cooling().zones().size());
        assertEquals(4, room.cooling().supplyUnits().size());
        assertEquals(5, room.cooling().exhaustUnits().size());
        assertEquals(5, room.rackCooling().units().size());
    }

    @Test
    void shouldMatchTheDocumentedCountsOfRoom02() {
        DatacenterDefinition room = room(ROOM_02);
        assertEquals("Small 4x6x8 Runtime Test", room.layout().room().name());
        assertEquals(4, distinctColumns(room));
        assertEquals(6, distinctRows(room));
        assertEquals(24, room.layout().racks().size());
        assertEquals(192, capacity(room));
        assertEquals(192, room.servers().size());
        assertEquals(3, room.layout().hotAisles().size());
        assertEquals(12, room.cooling().zones().size());
        assertEquals(2, room.cooling().supplyUnits().size());
        assertEquals(3, room.cooling().exhaustUnits().size());
        assertEquals(4, room.rackCooling().units().size());
    }

    @Test
    void shouldDeclareEverySlotCountPerRack() {
        for (RackDefinition rack : room(ROOM_01).layout().racks()) assertEquals(12, rack.slots().size());
        for (RackDefinition rack : room(ROOM_02).layout().racks()) assertEquals(8, rack.slots().size());
    }

    @Test
    void shouldDriveBothRoomsByUtilization() {
        for (RoomScopedDatacenterDefinition scoped : site.rooms())
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN, scoped.definition().dataInputMode());
    }

    // Site totals, keeping capacity and occupancy apart

    @Test
    void shouldAddUpTheSiteTotals() {
        int racks = 0;
        int slotCapacity = 0;
        int installedServers = 0;
        int hotAisles = 0;
        for (RoomScopedDatacenterDefinition scoped : site.rooms()) {
            DatacenterDefinition definition = scoped.definition();
            racks += definition.layout().racks().size();
            slotCapacity += capacity(definition);
            installedServers += definition.servers().size();
            hotAisles += definition.layout().hotAisles().size();
        }
        assertEquals(120, racks);
        assertEquals(1344, slotCapacity);
        assertEquals(1035, installedServers);
        assertEquals(8, hotAisles);
        // Capacity is not occupancy: the difference is the empty declared slots.
        assertEquals(309, slotCapacity - installedServers);
    }

    @Test
    void shouldKeepEmptySlotsInTheRoomThatDeclaresThem() {
        assertEquals(309, capacity(room(ROOM_01)) - room(ROOM_01).servers().size());
        assertEquals(0, capacity(room(ROOM_02)) - room(ROOM_02).servers().size());
    }

    // Identity: local keys collide, room-scoped keys do not

    @Test
    void shouldCollideLocallyAndStayDistinctWithRoomContext() {
        ServerLocation shared = new ServerLocation("C01", "R01", "S01");
        assertTrue(installs(room(ROOM_01), shared), "ROOM-01 must install the shared location");
        assertTrue(installs(room(ROOM_02), shared), "ROOM-02 must install the shared location");

        // The local keys of the two installed servers are equal, and so are their rack keys.
        assertEquals(shared, new ServerLocation("C01", "R01", "S01"));
        assertEquals(shared.rackLocation(), new RackLocation("C01", "R01"));

        RoomServerLocation first = new RoomServerLocation(ROOM_01, shared);
        RoomServerLocation second = new RoomServerLocation(ROOM_02, shared);
        assertNotEquals(first, second);
        assertNotEquals(first.rackLocation(), second.rackLocation());
        assertEquals(new RoomRackLocation(ROOM_01, new RackLocation("C01", "R01")), first.rackLocation());

        Set<RoomServerLocation> keys = new HashSet<>(List.of(first, second));
        assertEquals(2, keys.size());
    }

    @Test
    void shouldProduceOneGlobalKeyPerDeclaredRackAndServer() {
        Set<RoomRackLocation> rackKeys = new HashSet<>();
        Set<RoomServerLocation> serverKeys = new HashSet<>();
        Set<RackLocation> localRackKeys = new HashSet<>();
        Set<ServerLocation> localServerKeys = new HashSet<>();
        for (RoomScopedDatacenterDefinition scoped : site.rooms()) {
            RoomCode room = scoped.roomCode();
            for (RackDefinition rack : scoped.definition().layout().racks()) {
                RackLocation local = new RackLocation(rack.column(), rack.code());
                localRackKeys.add(local);
                rackKeys.add(new RoomRackLocation(room, local));
            }
            for (ServerDefinition server : scoped.definition().servers()) {
                ServerLocation local = new ServerLocation(server.column(), server.rackCode(), server.slot());
                localServerKeys.add(local);
                serverKeys.add(new RoomServerLocation(room, local));
            }
        }
        // One global key per declared rack and per installed server.
        assertEquals(120, rackKeys.size());
        assertEquals(1035, serverKeys.size());
        // Local keys alone lose the rooms that repeat them.
        assertEquals(96, localRackKeys.size());
        assertEquals(900, localServerKeys.size());
    }

    private static boolean installs(DatacenterDefinition definition, ServerLocation location) {
        return definition.servers().stream().anyMatch(server ->
                new ServerLocation(server.column(), server.rackCode(), server.slot()).equals(location));
    }

    // Format detection and duplicated identity

    @Test
    void shouldRejectTheScenarioOnTheSingleRoomEntryPoint() {
        DatacenterConfigException failure = assertThrows(DatacenterConfigException.class,
                () -> new JsonDatacenterConfigLoader().load(SCENARIO));
        assertTrue(failure.getMessage().contains("loadSite"), failure.getMessage());
        assertTrue(failure.getMessage().contains("rooms"), failure.getMessage());
    }

    @Test
    void shouldRejectACopyWhoseSecondRoomRestoresTheDuplicatedCode(@TempDir Path directory) throws IOException {
        String original = Files.readString(SCENARIO);
        String duplicated = original.replace("\"code\": \"ROOM-02\"", "\"code\": \"ROOM-01\"");
        assertNotEquals(original, duplicated, "the scenario must declare ROOM-02 to be restored");
        Path copy = Files.writeString(directory.resolve("duplicated.json"), duplicated);

        DatacenterConfigException failure = assertThrows(DatacenterConfigException.class,
                () -> new JsonDatacenterConfigLoader().loadSite(copy));
        assertTrue(failure.getMessage().contains("rooms[1]"), failure.getMessage());
        assertTrue(failure.getMessage().contains("ROOM-01"), failure.getMessage());

        // The distributed example is untouched and still loads.
        assertEquals(original, Files.readString(SCENARIO));
        assertDoesNotThrow(() -> new JsonDatacenterConfigLoader().loadSite(SCENARIO));
    }

    @Test
    void shouldReportPhysicalErrorsOnlyThroughTheSiteValidator() throws IOException {
        // The scenario is both structurally loadable and physically valid.
        DatacenterSiteDefinition loaded = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        assertDoesNotThrow(() -> new DatacenterSiteConfigValidator().validate(loaded));
        assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterSiteConfigValidator().validate(null));
    }
}

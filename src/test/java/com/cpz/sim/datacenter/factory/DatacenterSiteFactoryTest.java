package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.config.validation.DatacenterSiteConfigValidator;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class DatacenterSiteFactoryTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    private final DatacenterSiteFactory factory = new DatacenterSiteFactory();

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static int capacity(Datacenter datacenter) {
        int slots = 0;
        for (Rack rack : datacenter.getRacks()) slots += rack.getSlotCodes().size();
        return slots;
    }

    // Small in-memory fixtures

    private static ServerModelDefinition model(String modelCode) {
        return new ServerModelDefinition(modelCode, "CPZ", "Demo Server", 100.0f, 300.0f);
    }

    private static RackDefinition rack(String column, String code) {
        return new RackDefinition(code, column, "ROW-01", List.of("S01", "S02"));
    }

    private static ServerDefinition server(String column, String rackCode, String slot, String modelCode) {
        return new ServerDefinition(column, rackCode, slot, modelCode, "OK", ServerRole.GENERAL_PURPOSE, 1.0f);
    }

    private static DatacenterDefinition room(String roomCode, List<RackDefinition> racks,
                                             List<ServerModelDefinition> models, List<ServerDefinition> servers) {
        DatacenterLayoutDefinition layout = new DatacenterLayoutDefinition(
                new RoomDefinition(roomCode, "Room " + roomCode),
                List.of(new HotAisleDefinition("HA01", List.of("C01"))), racks);
        return new DatacenterDefinition("Definition " + roomCode, layout, models, servers);
    }

    private static DatacenterDefinition validRoom(String roomCode) {
        return room(roomCode, List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")));
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition(name, scoped);
    }

    // 1. The distributed scenario

    @Test
    void shouldBuildTheReferenceScenarioWithTheDocumentedCounts() {
        Map<RoomCode, Datacenter> models = factory.create(scenario());
        assertEquals(2, models.size());

        Datacenter first = models.get(ROOM_01);
        assertEquals(96, first.getRackCount());
        assertEquals(1152, capacity(first));
        assertEquals(843, first.getServerCount());

        Datacenter second = models.get(ROOM_02);
        assertEquals(24, second.getRackCount());
        assertEquals(192, capacity(second));
        assertEquals(192, second.getServerCount());

        int racks = first.getRackCount() + second.getRackCount();
        int slots = capacity(first) + capacity(second);
        int servers = first.getServerCount() + second.getServerCount();
        assertEquals(120, racks);
        assertEquals(1344, slots);
        assertEquals(1035, servers);
        assertEquals(309, slots - servers);
    }

    @Test
    void shouldResolveLocationsInTheBuiltModelsNotOnlyInTheJson() {
        Map<RoomCode, Datacenter> models = factory.create(scenario());
        for (RoomCode code : List.of(ROOM_01, ROOM_02)) {
            Datacenter datacenter = models.get(code);
            assertTrue(datacenter.findRack(new RackLocation("C01", "R01")).isPresent(), code.value());
            assertTrue(datacenter.getServer("C01", "R01", "S01").isPresent(), code.value());
            // Every installed server resolves through the model's own index.
            for (Server server : datacenter.getServers())
                assertSame(server, datacenter.getServer(server.getLocation()).orElseThrow());
        }
    }

    // 2. Equivalence with the single-room construction

    @Test
    void shouldMatchTheSingleRoomConstructionOfEveryRoom() {
        DatacenterSiteDefinition site = scenario();
        Map<RoomCode, Datacenter> models = factory.create(site);
        for (RoomScopedDatacenterDefinition scoped : site.rooms()) {
            Datacenter alone = new DatacenterFactory().create(scoped.definition());
            assertEquivalent(alone, models.get(scoped.roomCode()), scoped.roomCode().value());
        }
    }

    @Test
    void shouldMatchTheSingleRoomConstructionOfAnAdaptedTraditionalDefinition() {
        DatacenterDefinition traditional = validRoom("ROOM-A");
        Datacenter alone = new DatacenterFactory().create(traditional);
        Map<RoomCode, Datacenter> models = factory.create(DatacenterSiteDefinition.fromSingleRoom(traditional));
        assertEquals(1, models.size());
        assertEquivalent(alone, models.get(new RoomCode("ROOM-A")), "ROOM-A");
    }

    /** Compares two models through their real accessors, never by structural equality of mutable entities. */
    private static void assertEquivalent(Datacenter expected, Datacenter actual, String context) {
        assertEquals(expected.getRackCount(), actual.getRackCount(), context);
        assertEquals(expected.getServerCount(), actual.getServerCount(), context);
        for (int i = 0; i < expected.getRacks().size(); i++) {
            Rack expectedRack = expected.getRacks().get(i);
            Rack actualRack = actual.getRacks().get(i);
            assertEquals(expectedRack.getLocation(), actualRack.getLocation(), context);
            assertEquals(expectedRack.getRow(), actualRack.getRow(), context);
            assertEquals(expectedRack.getSlotCodes(), actualRack.getSlotCodes(), context);
            assertNotSame(expectedRack, actualRack, context);
        }
        for (int i = 0; i < expected.getServers().size(); i++) {
            Server expectedServer = expected.getServers().get(i);
            Server actualServer = actual.getServers().get(i);
            assertEquals(expectedServer.getLocation(), actualServer.getLocation(), context);
            assertEquals(expectedServer.getRole(), actualServer.getRole(), context);
            assertEquals(expectedServer.getStatus(), actualServer.getStatus(), context);
            assertEquals(expectedServer.getConfig().modelCode(), actualServer.getConfig().modelCode(), context);
            assertEquals(expectedServer.getConfig().idlePowerWatts(),
                    actualServer.getConfig().idlePowerWatts(), context);
            assertEquals(expectedServer.getConfig().maxPowerWatts(),
                    actualServer.getConfig().maxPowerWatts(), context);
            assertEquals(expectedServer.getConfig().thermalProperties(),
                    actualServer.getConfig().thermalProperties(), context);
            assertEquals(expectedServer.getConfig().thermalProtection(),
                    actualServer.getConfig().thermalProtection(), context);
            assertEquals(expectedServer.getCurrentPowerWatts(), actualServer.getCurrentPowerWatts(), context);
            assertNotSame(expectedServer, actualServer, context);
        }
        assertEquals(expected.getTotalItPowerWatts(), actual.getTotalItPowerWatts(), context);
    }

    // 3. Isolation between rooms of one site

    @Test
    void shouldKeepRoomsIsolatedWhenOneOfThemIsMutated() {
        Map<RoomCode, Datacenter> models = factory.create(scenario());
        ServerLocation shared = new ServerLocation("C01", "R01", "S01");

        Server inFirst = models.get(ROOM_01).getServer(shared).orElseThrow();
        Server inSecond = models.get(ROOM_02).getServer(shared).orElseThrow();
        assertEquals(inFirst.getLocation(), inSecond.getLocation());
        assertNotSame(inFirst, inSecond, "equal local locations must still be different objects");

        float secondPowerBefore = inSecond.getCurrentPowerWatts();
        float sitePowerOfSecondBefore = models.get(ROOM_02).getTotalItPowerWatts();
        HardwareStatus secondStatusBefore = inSecond.getStatus();
        double secondUtilizationBefore = inSecond.getUtilization();

        // Drive the first room's server to full utilization through the real API.
        inFirst.setUtilization(1.0);
        inFirst.updatePowerConsumption();
        assertEquals(inFirst.getConfig().maxPowerWatts(), inFirst.getCurrentPowerWatts());
        assertTrue(inFirst.getCurrentPowerWatts() > secondPowerBefore, "the change must be observable");

        // The second room keeps its own values and its own IT power.
        assertEquals(secondUtilizationBefore, inSecond.getUtilization());
        assertEquals(secondStatusBefore, inSecond.getStatus());
        assertEquals(secondPowerBefore, inSecond.getCurrentPowerWatts());
        assertEquals(sitePowerOfSecondBefore, models.get(ROOM_02).getTotalItPowerWatts());
    }

    // 4. Isolation between calls

    @Test
    void shouldNotShareMutableStateBetweenTwoCallsOnTheSameSite() {
        // Both rooms share the very same input lists and values; only the room code differs.
        List<RackDefinition> racks = List.of(rack("C01", "R01"));
        List<ServerModelDefinition> models = List.of(model("SRV-DEMO-001"));
        List<ServerDefinition> servers = List.of(server("C01", "R01", "S01", "SRV-DEMO-001"));
        DatacenterSiteDefinition site = site("Site",
                room("ROOM-A", racks, models, servers), room("ROOM-B", racks, models, servers));

        Map<RoomCode, Datacenter> first = factory.create(site);
        Map<RoomCode, Datacenter> second = factory.create(site);

        Server firstServer = first.get(new RoomCode("ROOM-A")).getServers().getFirst();
        Server secondServer = second.get(new RoomCode("ROOM-A")).getServers().getFirst();
        assertNotSame(firstServer, secondServer, "each call must build new servers");
        assertNotSame(first.get(new RoomCode("ROOM-A")).getRacks().getFirst(),
                second.get(new RoomCode("ROOM-A")).getRacks().getFirst(), "each call must build new racks");

        float untouchedPower = secondServer.getCurrentPowerWatts();
        firstServer.setStatus(HardwareStatus.OFFLINE);
        firstServer.setUtilization(1.0);
        firstServer.updatePowerConsumption();

        assertEquals(HardwareStatus.OK, secondServer.getStatus());
        assertEquals(untouchedPower, secondServer.getCurrentPowerWatts());
        // The other room of the same call is untouched too.
        assertEquals(HardwareStatus.OK, first.get(new RoomCode("ROOM-B")).getServers().getFirst().getStatus());
        // And the definition itself never changed.
        assertEquals("OK", servers.getFirst().status());
        assertEquals(1, site.rooms().getFirst().definition().servers().size());
    }

    // 5. Map contract

    @Test
    void shouldKeepDeclarationOrderAndRejectStructuralChanges() {
        Map<RoomCode, Datacenter> models =
                factory.create(site("Site", validRoom("ROOM-Z"), validRoom("ROOM-A"), validRoom("ROOM-M")));

        assertEquals(List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A"), new RoomCode("ROOM-M")),
                List.copyOf(models.keySet()));

        // A freshly built, equal RoomCode resolves the same entry.
        assertSame(models.get(new RoomCode("ROOM-A")), models.values().stream().toList().get(1));

        Datacenter any = models.values().iterator().next();
        assertThrows(UnsupportedOperationException.class, () -> models.put(new RoomCode("ROOM-X"), any));
        assertThrows(UnsupportedOperationException.class, () -> models.remove(new RoomCode("ROOM-Z")));
        assertThrows(UnsupportedOperationException.class, models::clear);
    }

    @Test
    void shouldBuildASiteOfOneRoom() {
        Map<RoomCode, Datacenter> models = factory.create(site("Site", validRoom("ROOM-A")));
        assertEquals(1, models.size());
        assertEquals(List.of(new RoomCode("ROOM-A")), List.copyOf(models.keySet()));
    }

    @Test
    void shouldRejectNullSite() {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> factory.create(null));
        assertTrue(failure.getMessage().contains("site"), failure.getMessage());
    }

    // 6. Invalid sites

    @Test
    void shouldPropagateTheSiteValidationFailureUnchanged() {
        DatacenterDefinition firstBroken = room("ROOM-Z",
                List.of(new RackDefinition("", "", "ROW-01", List.of("S01"))),
                List.of(model("SRV-DEMO-001")), List.of());
        DatacenterDefinition lastBroken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")));
        DatacenterSiteDefinition site = site("Site", firstBroken, validRoom("ROOM-M"), lastBroken);

        DatacenterConfigValidationException expected = assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterSiteConfigValidator().validate(site));
        DatacenterConfigValidationException actual = assertThrows(DatacenterConfigValidationException.class,
                () -> factory.create(site));

        // Same type and the very same accumulated message as validating directly.
        assertEquals(expected.getMessage(), actual.getMessage());
        assertTrue(actual.getMessage().contains("rooms[0] (room code 'ROOM-Z')"), actual.getMessage());
        assertTrue(actual.getMessage().contains("rooms[2] (room code 'ROOM-A')"), actual.getMessage());
    }

    @Test
    void shouldBuildAValidSiteAfterRejectingAnInvalidOne() {
        DatacenterSiteDefinition broken = site("Broken", room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")), List.of(server("C01", "R01", "S99", "SRV-DEMO-001"))));
        assertThrows(DatacenterConfigValidationException.class, () -> factory.create(broken));

        Map<RoomCode, Datacenter> models = assertDoesNotThrow(() -> factory.create(site("Valid", validRoom("ROOM-A"))));
        assertEquals(1, models.size());
        assertEquals(1, models.get(new RoomCode("ROOM-A")).getServerCount());
    }

    @Test
    void shouldBuildNoRoomWhenALaterRoomIsInvalid() {
        DatacenterDefinition valid = validRoom("ROOM-A");
        DatacenterSiteDefinition site = site("Site", valid, room("ROOM-B", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")), List.of(server("C01", "R01", "S99", "SRV-DEMO-001"))));

        assertThrows(DatacenterConfigValidationException.class, () -> factory.create(site));
        // Nothing partial is returned or kept: a later valid site still builds from scratch.
        Map<RoomCode, Datacenter> models = factory.create(site("Site", valid));
        assertEquals(List.of(new RoomCode("ROOM-A")), List.copyOf(models.keySet()));
    }
}

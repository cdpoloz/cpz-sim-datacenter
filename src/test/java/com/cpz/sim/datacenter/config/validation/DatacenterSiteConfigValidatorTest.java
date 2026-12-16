package com.cpz.sim.datacenter.config.validation;

import com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingSystemOptionsDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneInfluenceConfigDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.definition.SupplyCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class DatacenterSiteConfigValidatorTest {

    @TempDir
    Path tempDirectory;

    private final DatacenterSiteConfigValidator validator = new DatacenterSiteConfigValidator();
    private final DatacenterConfigValidator roomValidator = new DatacenterConfigValidator();

    private static ServerModelDefinition model(String modelCode) {
        return new ServerModelDefinition(modelCode, "CPZ", "Demo Server", 100.0f, 300.0f);
    }

    private static RackDefinition rack(String column, String code) {
        return new RackDefinition(code, column, "ROW-01", List.of("S01", "S02"));
    }

    private static ServerDefinition server(String column, String rackCode, String slot, String modelCode) {
        return new ServerDefinition(column, rackCode, slot, modelCode, "OK", ServerRole.GENERAL_PURPOSE, 1.0f);
    }

    /** A room that passes every physical rule, with the same local identifiers in every instance. */
    private static DatacenterDefinition validRoom(String roomCode) {
        return room(roomCode, List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), null);
    }

    private static DatacenterDefinition room(
            String roomCode,
            List<RackDefinition> racks,
            List<ServerModelDefinition> models,
            List<ServerDefinition> servers,
            CoolingConfigDefinition cooling
    ) {
        DatacenterLayoutDefinition layout = new DatacenterLayoutDefinition(
                new RoomDefinition(roomCode, "Room " + roomCode),
                List.of(new HotAisleDefinition("HA01", List.of("C01"))),
                racks);
        return new DatacenterDefinition("Definition " + roomCode, layout, models, servers,
                null, null, cooling);
    }

    /** Cooling whose unit and zone codes repeat across rooms on purpose. */
    private static CoolingConfigDefinition cooling() {
        return new CoolingConfigDefinition(
                List.of(new CoolingZoneConfigDefinition("ZONE-01", List.of("C01"), List.of("R01"))),
                List.of(new SupplyCoolingUnitConfigDefinition("SUPPLY-01", 8.0, 100_000.0, 18.0,
                        List.of(new CoolingZoneInfluenceConfigDefinition("ZONE-01", 1.0)), true)),
                List.of(),
                new CoolingSystemOptionsDefinition(1.2, 1005.0, 22.0, 0.4, 0.1, 50.0, 30.0));
    }

    private static RoomScopedDatacenterDefinition scoped(DatacenterDefinition definition) {
        return new RoomScopedDatacenterDefinition(definition);
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scopedRooms = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scopedRooms.add(scoped(definition));
        return new DatacenterSiteDefinition(name, scopedRooms);
    }

    private static List<String> lines(DatacenterConfigValidationException failure) {
        return List.of(failure.getMessage().split(System.lineSeparator()));
    }

    /** Diagnostics of one definition obtained only through the traditional public API. */
    private List<String> publicApiDiagnostics(DatacenterDefinition definition) {
        try {
            roomValidator.validate(definition);
            return List.of();
        } catch (DatacenterConfigValidationException failure) {
            return List.of(failure.getMessage().split(System.lineSeparator()));
        }
    }

    // 1. Null, one room, several rooms, adapted traditional definition

    @Test
    void shouldRejectNullSite() {
        DatacenterConfigValidationException failure =
                assertThrows(DatacenterConfigValidationException.class, () -> validator.validate(null));
        assertTrue(failure.getMessage().contains("cannot be null"), failure.getMessage());
    }

    @Test
    void shouldAcceptValidSiteOfOneRoom() {
        assertDoesNotThrow(() -> validator.validate(site("Site", validRoom("ROOM-A"))));
    }

    @Test
    void shouldAcceptValidSiteOfSeveralRooms() {
        assertDoesNotThrow(() -> validator.validate(
                site("Site", validRoom("ROOM-A"), validRoom("ROOM-B"), validRoom("ROOM-C"))));
    }

    @Test
    void shouldAcceptATraditionalDefinitionAdaptedByFromSingleRoom() {
        DatacenterSiteDefinition adapted = DatacenterSiteDefinition.fromSingleRoom(validRoom("ROOM-A"));
        assertDoesNotThrow(() -> validator.validate(adapted));
    }

    @Test
    void shouldAcceptATraditionalDefinitionWithoutRoomMetadataAdaptedByFromSingleRoom() {
        DatacenterDefinition withoutRoom = new DatacenterDefinition("Legacy",
                new DatacenterLayoutDefinition(null, List.of(new HotAisleDefinition("HA01", List.of("C01"))),
                        List.of(rack("C01", "R01"))),
                List.of(model("SRV-DEMO-001")), List.of(server("C01", "R01", "S01", "SRV-DEMO-001")));
        DatacenterSiteDefinition adapted = DatacenterSiteDefinition.fromSingleRoom(withoutRoom);
        assertDoesNotThrow(() -> validator.validate(adapted));
        assertEquals("ROOM-01", adapted.rooms().getFirst().roomCode().value());
    }

    // 2. Repeated local identifiers across rooms

    @Test
    void shouldAcceptTwoRoomsRepeatingEveryLocalIdentifier() {
        DatacenterDefinition first = room("ROOM-A", List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), cooling());
        DatacenterDefinition second = room("ROOM-B", List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), cooling());

        // Each one is valid on its own through the traditional API.
        assertDoesNotThrow(() -> roomValidator.validate(first));
        assertDoesNotThrow(() -> roomValidator.validate(second));
        // And together, with identical racks, models, servers, hot aisles, zones and cooling units.
        assertDoesNotThrow(() -> validator.validate(site("Site", first, second)));
    }

    @Test
    void shouldKeepCoolingUnitCodeUniquenessScopedToOneRoom() {
        DatacenterDefinition first = room("ROOM-A", List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), cooling());
        DatacenterDefinition second = room("ROOM-B", List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), cooling());
        assertEquals("SUPPLY-01", first.cooling().supplyUnits().getFirst().code());
        assertEquals("SUPPLY-01", second.cooling().supplyUnits().getFirst().code());
        assertDoesNotThrow(() -> validator.validate(site("Site", first, second)));
    }

    // 3. Reference isolation

    @Test
    void shouldNotResolveARackAcrossRooms() {
        DatacenterDefinition owner = validRoom("ROOM-A");
        DatacenterDefinition offender = room("ROOM-B", List.of(rack("C02", "R02")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-DEMO-001")), null);

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", owner, offender)));
        List<String> reported = lines(failure);
        assertTrue(reported.stream().allMatch(line -> line.startsWith("rooms[1] (room code 'ROOM-B'): ")),
                failure.getMessage());
        assertFalse(failure.getMessage().contains("ROOM-A"), failure.getMessage());
    }

    @Test
    void shouldNotResolveAServerModelAcrossRooms() {
        DatacenterDefinition owner = room("ROOM-A", List.of(rack("C01", "R01")), List.of(model("SRV-ONLY-HERE")),
                List.of(server("C01", "R01", "S01", "SRV-ONLY-HERE")), null);
        DatacenterDefinition offender = room("ROOM-B", List.of(rack("C01", "R01")), List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S01", "SRV-ONLY-HERE")), null);

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", owner, offender)));
        List<String> reported = lines(failure);
        assertEquals(1, reported.size(), failure.getMessage());
        assertTrue(reported.getFirst().startsWith("rooms[1] (room code 'ROOM-B'): "), failure.getMessage());
        assertTrue(reported.getFirst().contains("SRV-ONLY-HERE"), failure.getMessage());
    }

    // 4. Accumulation across rooms

    @Test
    void shouldAccumulateDiagnosticsOfEveryFailingRoomInDeclarationOrder() {
        DatacenterDefinition firstBroken = room("ROOM-Z",
                List.of(new RackDefinition("", "", "ROW-01", List.of("S01"))),
                List.of(model("SRV-DEMO-001")), List.of(), null);
        DatacenterDefinition middleValid = validRoom("ROOM-M");
        DatacenterDefinition lastBroken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", firstBroken, middleValid, lastBroken)));
        List<String> reported = lines(failure);

        // Several independent diagnostics in the first room, none in the middle one, one in the last.
        List<String> fromFirst = reported.stream().filter(l -> l.startsWith("rooms[0] ")).toList();
        List<String> fromMiddle = reported.stream().filter(l -> l.startsWith("rooms[1] ")).toList();
        List<String> fromLast = reported.stream().filter(l -> l.startsWith("rooms[2] ")).toList();
        assertTrue(fromFirst.size() > 1, failure.getMessage());
        assertTrue(fromMiddle.isEmpty(), failure.getMessage());
        assertEquals(1, fromLast.size(), failure.getMessage());
        assertEquals(fromFirst.size() + fromLast.size(), reported.size(), failure.getMessage());

        // Declaration order, not alphabetical order of the codes: ROOM-Z is reported before ROOM-A.
        assertTrue(reported.getFirst().startsWith("rooms[0] (room code 'ROOM-Z'): "), failure.getMessage());
        assertTrue(reported.getLast().startsWith("rooms[2] (room code 'ROOM-A'): "), failure.getMessage());
        assertEquals(fromFirst, reported.subList(0, fromFirst.size()), failure.getMessage());
        assertEquals(fromLast, reported.subList(reported.size() - fromLast.size(), reported.size()),
                failure.getMessage());
    }

    @Test
    void shouldKeepAnIdenticalLocalDiagnosticOfTwoDifferentRooms() {
        DatacenterDefinition firstBroken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);
        DatacenterDefinition secondBroken = room("ROOM-B", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", firstBroken, secondBroken)));
        List<String> reported = lines(failure);
        assertEquals(2, reported.size(), failure.getMessage());
        assertTrue(reported.get(0).startsWith("rooms[0] (room code 'ROOM-A'): "), failure.getMessage());
        assertTrue(reported.get(1).startsWith("rooms[1] (room code 'ROOM-B'): "), failure.getMessage());
        // The local text is identical; only the room context differs.
        assertEquals(reported.get(0).substring("rooms[0] (room code 'ROOM-A'): ".length()),
                reported.get(1).substring("rooms[1] (room code 'ROOM-B'): ".length()));
    }

    @Test
    void shouldKeepRepeatedIdenticalDiagnosticsOfOneRoom() {
        // Three equal slot codes make the local validator emit the very same message twice.
        DatacenterDefinition broken = room("ROOM-A",
                List.of(new RackDefinition("R01", "C01", "ROW-01", List.of("S01", "S01", "S01"))),
                List.of(model("SRV-DEMO-001")), List.of(), null);
        List<String> local = publicApiDiagnostics(broken);
        assertEquals(2, local.size(), String.join(" | ", local));
        assertEquals(local.get(0), local.get(1));

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", broken)));
        List<String> reported = lines(failure);
        assertEquals(2, reported.size(), failure.getMessage());
        assertEquals(reported.get(0), reported.get(1));
    }

    @Test
    void shouldUseTheExactRoomCodeAndNotTheDefinitionName() {
        DatacenterDefinition broken = room(" room-a ", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);
        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", broken)));
        assertTrue(failure.getMessage().startsWith("rooms[0] (room code ' room-a '): "), failure.getMessage());
    }

    // 5. Equivalence with the traditional public API

    @Test
    void shouldMatchTheDiagnosticsOfTheTraditionalPublicApiPerRoom() {
        DatacenterDefinition firstBroken = room("ROOM-Z",
                List.of(new RackDefinition("", "", "ROW-01", List.of("S01"))),
                List.of(model("SRV-DEMO-001")), List.of(), null);
        DatacenterDefinition lastBroken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);

        List<String> expected = new ArrayList<>();
        for (String diagnostic : publicApiDiagnostics(firstBroken))
            expected.add("rooms[0] (room code 'ROOM-Z'): " + diagnostic);
        for (String diagnostic : publicApiDiagnostics(lastBroken))
            expected.add("rooms[1] (room code 'ROOM-A'): " + diagnostic);

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", firstBroken, lastBroken)));
        assertEquals(expected, lines(failure));
    }

    @Test
    void shouldPreserveTheLocalValidatorBehaviourAfterTheRefactor() {
        assertDoesNotThrow(() -> roomValidator.validate(validRoom("ROOM-A")));

        DatacenterConfigValidationException nullFailure = assertThrows(DatacenterConfigValidationException.class,
                () -> roomValidator.validate(null));
        assertEquals("Datacenter definition cannot be null", nullFailure.getMessage());

        DatacenterDefinition broken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);
        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> roomValidator.validate(broken));
        assertFalse(failure.getMessage().contains("rooms["), "the traditional path must carry no site context");
    }

    // 6. Reuse of one instance

    @Test
    void shouldReuseOneInstanceWithoutCarryingDiagnosticsOver() {
        DatacenterDefinition broken = room("ROOM-A", List.of(rack("C01", "R01")),
                List.of(model("SRV-DEMO-001")),
                List.of(server("C01", "R01", "S99", "SRV-DEMO-001")), null);

        DatacenterConfigValidationException first = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", broken)));
        assertEquals(1, lines(first).size(), first.getMessage());

        assertDoesNotThrow(() -> validator.validate(site("Site", validRoom("ROOM-OK"))));

        DatacenterConfigValidationException second = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(site("Site", broken)));
        assertEquals(lines(first), lines(second));
    }

    // 7. Minimal integration with loadSite

    @Test
    void shouldLoadAStructurallyValidSiteAndFailOnlyWhenValidated() throws IOException {
        String json = """
                {
                  "name": "Site",
                  "rooms": [
                    {
                      "name": "Room A",
                      "layout": {
                        "room": { "code": "ROOM-A", "name": "A" },
                        "racks": [ { "code": "R01", "column": "C01", "row": "ROW-01", "slots": ["S01"] } ]
                      },
                      "serverModels": [
                        { "modelCode": "MODEL-01", "manufacturer": "CPZ", "model": "Demo",
                          "idlePowerWatts": 100.0, "maxPowerWatts": 300.0 }
                      ],
                      "servers": [
                        { "column": "C01", "rackCode": "R99", "slot": "S01", "modelCode": "MODEL-01",
                          "status": "OK", "workloadFactor": 1.0 }
                      ]
                    }
                  ]
                }
                """;
        Path path = Files.writeString(tempDirectory.resolve("site.json"), json);

        DatacenterSiteDefinition loaded = assertDoesNotThrow(() -> new JsonDatacenterConfigLoader().loadSite(path));
        assertEquals(1, loaded.roomCount());

        DatacenterConfigValidationException failure = assertThrows(DatacenterConfigValidationException.class,
                () -> validator.validate(loaded));
        assertTrue(failure.getMessage().startsWith("rooms[0] (room code 'ROOM-A'): "), failure.getMessage());
        assertTrue(failure.getMessage().contains("R99"), failure.getMessage());
    }
}

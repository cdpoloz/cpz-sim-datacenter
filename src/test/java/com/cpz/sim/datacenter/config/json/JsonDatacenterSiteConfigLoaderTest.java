package com.cpz.sim.datacenter.config.json;

import com.cpz.sim.datacenter.config.DatacenterConfigException;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.health.ServerAlertPolicy;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Format detection and strict site loading.
 *
 * @author CPZ
 */
class JsonDatacenterSiteConfigLoaderTest {

    @TempDir
    Path tempDirectory;

    private int fileCounter;

    private Path write(String json) throws IOException {
        return Files.writeString(tempDirectory.resolve("config-" + fileCounter++ + ".json"), json);
    }

    /** One complete room body, without the enclosing braces, carrying every optional block. */
    private static String roomBody(String name, String roomBlock, String column) {
        return """
                  "name": "%s",
                  "dataInputMode": "POWER_DRIVEN",
                  "powerInputGranularity": "RACK",
                  "temperatureInputGranularity": "AISLE",
                  "alertPolicy": { "highUtilizationEnabled": false },
                  "layout": {
                    %s
                    "hotAisles": [ { "code": "HA01", "columns": ["%s"] } ],
                    "racks": [ { "code": "R01", "column": "%s", "row": "ROW-01", "slots": ["S01", "S02"] } ]
                  },
                  "serverModels": [
                    { "modelCode": "MODEL-01", "manufacturer": "CPZ", "model": "Demo",
                      "idlePowerWatts": 100.0, "maxPowerWatts": 300.0 }
                  ],
                  "servers": [
                    { "column": "%s", "rackCode": "R01", "slot": "S01", "modelCode": "MODEL-01",
                      "status": "OK", "role": "AI", "workloadFactor": 1.5 }
                  ],
                  "temperature": {
                    "ambientTemperatureCelsius": 21.5, "defaultInitialTemperatureCelsius": 32.5,
                    "thermalCapacityJoulesPerCelsius": 4321.0, "heatDissipationWattsPerCelsius": 7.5
                  },
                  "health": {
                    "utilization": { "alertAtOrAbove": 0.91, "clearAtOrBelow": 0.71 },
                    "temperatureCelsius": { "alertAtOrAbove": 71.0, "clearAtOrBelow": 61.0 }
                  },
                  "roomAirTemperature": {
                    "initialTemperatureCelsius": 23.5, "effectiveThermalCapacityJoulesPerCelsius": 987654.0,
                    "environmentTemperatureCelsius": 27.5, "environmentHeatTransferWattsPerCelsius": 345.0
                  },
                  "cooling": {
                    "zones": [ { "code": "ZONE-01", "columns": ["%s"], "rackCodes": ["R01"] } ],
                    "supplyUnits": [], "exhaustUnits": [],
                    "options": {
                      "airDensityKilogramsPerCubicMeter": 1.2,
                      "airSpecificHeatJoulesPerKilogramKelvin": 1005.0,
                      "initialInletAirTemperatureCelsius": 19.5,
                      "maximumRecirculationFraction": 0.4,
                      "residualRecirculationFraction": 0.1,
                      "effectiveZoneAirVolumeCubicMeters": 55.0,
                      "recirculationResponseTimeSeconds": 32.0
                    }
                  }
                """.formatted(name, roomBlock, column, column, column, column);
    }

    private static String roomBlock(String code, String name) {
        return "\"room\": { \"code\": " + code + ", \"name\": \"" + name + "\" },";
    }

    private static String quoted(String value) {
        return "\"" + value + "\"";
    }

    private static String traditional(String name, String roomBlock) {
        return "{\n" + roomBody(name, roomBlock, "C01") + "}\n";
    }

    private static String site(String name, String... rooms) {
        return "{\n  \"name\": \"" + name + "\",\n  \"rooms\": [\n"
                + String.join(",\n", rooms) + "\n  ]\n}\n";
    }

    private static String room(String name, String code, String column) {
        return "{\n" + roomBody(name, roomBlock(quoted(code), "Room " + code), column) + "}";
    }

    /** Traditional file whose root {@code name} is replaced by a raw JSON token, or removed entirely. */
    private static String traditionalWithRawName(String rawNameToken, String roomBlock) {
        String json = traditional("PLACEHOLDER", roomBlock);
        String replacement = rawNameToken == null ? "" : "\"name\": " + rawNameToken + ",";
        return json.replaceFirst("\"name\": \"PLACEHOLDER\",", java.util.regex.Matcher.quoteReplacement(replacement));
    }

    private static JsonDatacenterConfigLoader loader() {
        return new JsonDatacenterConfigLoader();
    }

    private static String messages(Throwable exception) {
        StringBuilder builder = new StringBuilder();
        for (Throwable current = exception; current != null; current = current.getCause())
            if (current.getMessage() != null) builder.append(current.getMessage()).append('\n');
        return builder.toString();
    }

    // 1. Traditional files

    @Test
    void shouldLoadTraditionalFileWithRoomMetadataUnchanged() throws IOException {
        Path path = write(traditional("Traditional", roomBlock(quoted("ROOM-A"), "Main")));
        DatacenterDefinition definition = loader().load(path);
        assertEquals("Traditional", definition.name());
        assertEquals("ROOM-A", definition.layout().room().code());
        assertEquals("Main", definition.layout().room().name());
    }

    @Test
    void shouldLoadTraditionalFileWithoutRoomMetadataWithoutAddingAny() throws IOException {
        Path path = write(traditional("Traditional", ""));
        DatacenterDefinition definition = loader().load(path);
        assertNull(definition.layout().room(), "load must not invent room metadata");
    }

    @Test
    void shouldApplyTheFallbackOnlyThroughLoadSite() throws IOException {
        Path path = write(traditional("Traditional", ""));
        assertNull(loader().load(path).layout().room());

        DatacenterSiteDefinition site = loader().loadSite(path);
        assertEquals("Traditional", site.name());
        assertEquals(1, site.roomCount());
        assertEquals(new RoomCode("ROOM-01"), site.rooms().getFirst().roomCode());
        assertEquals("ROOM-01", site.rooms().getFirst().definition().layout().room().code());
    }

    @Test
    void shouldKeepTheDeclaredCodeWhenAdaptingATraditionalFile() throws IOException {
        Path path = write(traditional("Traditional", roomBlock(quoted("ROOM-A"), "Main")));
        DatacenterSiteDefinition site = loader().loadSite(path);
        assertEquals(new RoomCode("ROOM-A"), site.rooms().getFirst().roomCode());
        assertEquals("Main", site.rooms().getFirst().definition().layout().room().name());
    }

    @Test
    void shouldKeepIgnoringUnrelatedRootExtensionsOfATraditionalFile() throws IOException {
        String json = traditional("Traditional", roomBlock(quoted("ROOM-A"), "Main"))
                .replaceFirst("\\{", "{\n  \"someFutureExtension\": { \"anything\": 1 },");
        Path path = write(json);
        assertEquals("ROOM-A", loader().load(path).layout().room().code());
        assertEquals(1, loader().loadSite(path).roomCount());
    }

    // 2. Site files

    @Test
    void shouldLoadSiteWithASingleRoom() throws IOException {
        Path path = write(site("Site", room("Room A", "ROOM-A", "C01")));
        DatacenterSiteDefinition loaded = loader().loadSite(path);
        assertEquals("Site", loaded.name());
        assertEquals(1, loaded.roomCount());
        assertEquals(new RoomCode("ROOM-A"), loaded.rooms().getFirst().roomCode());
    }

    @Test
    void shouldLoadTwoRoomsInDeclarationOrderWithRepeatedLocalLocations() throws IOException {
        Path path = write(site("Site", room("Room Z", "ROOM-Z", "C01"), room("Room A", "ROOM-A", "C01")));
        DatacenterSiteDefinition loaded = loader().loadSite(path);

        assertEquals(2, loaded.roomCount());
        assertEquals(List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A")),
                loaded.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());

        RackDefinition firstRack = loaded.rooms().get(0).definition().layout().racks().getFirst();
        RackDefinition secondRack = loaded.rooms().get(1).definition().layout().racks().getFirst();
        assertEquals(firstRack.column(), secondRack.column());
        assertEquals(firstRack.code(), secondRack.code());
        assertEquals(firstRack.slots(), secondRack.slots());

        ServerDefinition firstServer = loaded.rooms().get(0).definition().servers().getFirst();
        ServerDefinition secondServer = loaded.rooms().get(1).definition().servers().getFirst();
        assertEquals(firstServer.column(), secondServer.column());
        assertEquals(firstServer.rackCode(), secondServer.rackCode());
        assertEquals(firstServer.slot(), secondServer.slot());
    }

    @Test
    void shouldFindRoomsByCodeAndRejectUnknownOnes() throws IOException {
        Path path = write(site("Site", room("Room Z", "ROOM-Z", "C01"), room("Room A", "ROOM-A", "C01")));
        DatacenterSiteDefinition loaded = loader().loadSite(path);
        assertTrue(loaded.findRoom(new RoomCode("ROOM-A")).isPresent());
        assertTrue(loaded.findRoom(new RoomCode("ROOM-Z")).isPresent());
        assertEquals(Optional.empty(), loaded.findRoom(new RoomCode("ROOM-Q")));
        assertEquals(Optional.empty(), loaded.findRoom(new RoomCode("room-a")));
    }

    @Test
    void shouldPreserveNonDefaultOptionalBlocksOfEveryRoom() throws IOException {
        Path path = write(site("Site", room("Room Z", "ROOM-Z", "C01"), room("Room A", "ROOM-A", "C01")));
        for (RoomScopedDatacenterDefinition scoped : loader().loadSite(path).rooms()) {
            DatacenterDefinition definition = scoped.definition();
            assertEquals(DatacenterDataInputMode.POWER_DRIVEN, definition.dataInputMode());
            assertEquals(PowerInputGranularity.RACK, definition.powerInputGranularity());
            assertEquals(TemperatureInputGranularity.AISLE, definition.temperatureInputGranularity());
            assertEquals(new ServerAlertPolicy(false), definition.alertPolicy());
            assertEquals(21.5, definition.temperature().ambientTemperatureCelsius());
            assertEquals(0.91, definition.health().utilization().alertAtOrAbove());
            assertEquals(23.5, definition.roomAirTemperature().initialTemperatureCelsius());
            assertEquals("ZONE-01", definition.cooling().zones().getFirst().code());
            assertEquals(19.5, definition.cooling().options().initialInletAirTemperatureCelsius());
            assertEquals("HA01", definition.layout().hotAisles().getFirst().code());
            assertEquals(List.of("C01"), definition.layout().hotAisles().getFirst().columns());
            assertEquals("AI", definition.servers().getFirst().role().name());
            assertEquals(1.5f, definition.servers().getFirst().workloadFactor());
        }
    }

    @Test
    void shouldMatchTheSameRoomLoadedIndividually() throws IOException {
        Path sitePath = write(site("Site", room("Room A", "ROOM-A", "C01")));
        Path roomPath = write(traditional("Room A", roomBlock(quoted("ROOM-A"), "Room ROOM-A")));

        DatacenterDefinition fromSite = loader().loadSite(sitePath).rooms().getFirst().definition();
        DatacenterDefinition alone = loader().load(roomPath);

        // Value-based records compare directly.
        assertEquals(alone.name(), fromSite.name());
        assertEquals(alone.layout().room(), fromSite.layout().room());
        assertEquals(alone.layout().hotAisles(), fromSite.layout().hotAisles());
        assertEquals(alone.temperature(), fromSite.temperature());
        assertEquals(alone.health(), fromSite.health());
        assertEquals(alone.cooling(), fromSite.cooling());
        assertEquals(alone.roomAirTemperature(), fromSite.roomAirTemperature());
        assertEquals(alone.rackCooling(), fromSite.rackCooling());
        assertEquals(alone.alertPolicy(), fromSite.alertPolicy());
        assertEquals(alone.dataInputMode(), fromSite.dataInputMode());
        assertEquals(alone.powerInputGranularity(), fromSite.powerInputGranularity());
        assertEquals(alone.temperatureInputGranularity(), fromSite.temperatureInputGranularity());

        // RackDefinition and ServerDefinition do not implement equals: compare their fields.
        assertEquals(alone.layout().racks().size(), fromSite.layout().racks().size());
        for (int i = 0; i < alone.layout().racks().size(); i++) {
            RackDefinition expected = alone.layout().racks().get(i);
            RackDefinition actual = fromSite.layout().racks().get(i);
            assertEquals(expected.code(), actual.code());
            assertEquals(expected.column(), actual.column());
            assertEquals(expected.row(), actual.row());
            assertEquals(expected.slots(), actual.slots());
            assertEquals(expected.slotCount(), actual.slotCount());
        }
        assertEquals(alone.servers().size(), fromSite.servers().size());
        for (int i = 0; i < alone.servers().size(); i++) {
            ServerDefinition expected = alone.servers().get(i);
            ServerDefinition actual = fromSite.servers().get(i);
            assertEquals(expected.column(), actual.column());
            assertEquals(expected.rackCode(), actual.rackCode());
            assertEquals(expected.slot(), actual.slot());
            assertEquals(expected.modelCode(), actual.modelCode());
            assertEquals(expected.status(), actual.status());
            assertEquals(expected.role(), actual.role());
            assertEquals(expected.workloadFactor(), actual.workloadFactor());
        }
        assertEquals(alone.serverModels(), fromSite.serverModels());
    }

    // 3. Hybrid files

    @Test
    void shouldRejectHybridOnBothMethods() throws IOException {
        String json = traditional("Hybrid", roomBlock(quoted("ROOM-A"), "Main"))
                .replaceFirst("\\{", "{\n  \"rooms\": [ " + room("Room B", "ROOM-B", "C02") + " ],");
        Path path = write(json);
        assertTrue(messages(assertThrows(DatacenterConfigException.class, () -> loader().load(path)))
                .contains("loadSite"));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectNullRoomsBesideATraditionalDefinition() throws IOException {
        String json = traditional("Hybrid", roomBlock(quoted("ROOM-A"), "Main"))
                .replaceFirst("\\{", "{\n  \"rooms\": null,");
        Path path = write(json);
        assertThrows(DatacenterConfigException.class, () -> loader().load(path));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectAdditionalRoomsOnBothMethods() throws IOException {
        String json = traditional("Hybrid", roomBlock(quoted("ROOM-A"), "Main"))
                .replaceFirst("\\{", "{\n  \"additionalRooms\": [ " + room("Room B", "ROOM-B", "C02") + " ],");
        Path path = write(json);
        assertTrue(messages(assertThrows(DatacenterConfigException.class, () -> loader().load(path)))
                .contains("additionalRooms"));
        assertTrue(messages(assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path)))
                .contains("additionalRooms"));
    }

    @Test
    void shouldRejectAValidSingleRoomSiteOnLoad() throws IOException {
        Path path = write(site("Site", room("Room A", "ROOM-A", "C01")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().load(path));
        assertTrue(messages(failure).contains("loadSite"), messages(failure));
        assertEquals(1, loader().loadSite(path).roomCount());
    }

    // 4. Structural rejections of the site format

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"text\"", "123", "true", "null", ""})
    void shouldRejectNonObjectRoot(String json) throws IOException {
        Path path = write(json);
        assertThrows(DatacenterConfigException.class, () -> loader().load(path));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectSiteWithoutName() throws IOException {
        Path path = write("{ \"rooms\": [ " + room("Room A", "ROOM-A", "C01") + " ] }");
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"   \"", "\"\\t\"", "123", "true", "null"})
    void shouldRejectInvalidSiteName(String name) throws IOException {
        Path path = write("{ \"name\": " + name + ", \"rooms\": [ " + room("Room A", "ROOM-A", "C01") + " ] }");
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectFileWithNeitherRoomsNorTraditionalStructure() throws IOException {
        Path path = write("{ \"name\": \"Nothing\" }");
        assertThrows(DatacenterConfigException.class, () -> loader().load(path));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{}", "\"text\"", "123", "null"})
    void shouldRejectInvalidRoomsValue(String rooms) throws IOException {
        Path path = write("{ \"name\": \"Site\", \"rooms\": " + rooms + " }");
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "123", "\"text\"", "[]", "true"})
    void shouldRejectInvalidRoomElement(String element) throws IOException {
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms[0]"), messages(failure));
    }

    @Test
    void shouldRejectNestedSite() throws IOException {
        String nested = "{ \"name\": \"Nested\", \"rooms\": [ " + room("Room A", "ROOM-A", "C01") + " ] }";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + nested + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms"), messages(failure));
    }

    @ParameterizedTest
    @ValueSource(strings = {"roomCode", "room", "id", "additionalRooms", "layoutVersion"})
    void shouldRejectUnknownPropertyInARoomElement(String property) throws IOException {
        String element = room("Room A", "ROOM-A", "C01")
                .replaceFirst("\\{", "{\n  \"" + property + "\": \"ROOM-A\",");
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains(property), messages(failure));
    }

    @ParameterizedTest
    @ValueSource(strings = {"layout", "servers", "serverModels", "cooling", "somethingElse"})
    void shouldRejectExtraRootPropertyBesideRooms(String property) throws IOException {
        Path path = write("{ \"name\": \"Site\", \"" + property + "\": {}, \"rooms\": [ "
                + room("Room A", "ROOM-A", "C01") + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains(property), messages(failure));
    }

    // 5. Room identity

    @Test
    void shouldRejectRoomWithoutRoomBlock() throws IOException {
        String element = "{\n" + roomBody("Room A", "", "C01") + "}";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms[0].layout.room"), messages(failure));
    }

    @Test
    void shouldRejectRoomWithoutCode() throws IOException {
        String element = "{\n" + roomBody("Room A", "\"room\": { \"name\": \"A\" },", "C01") + "}";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms[0].layout.room.code"), messages(failure));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\"   \"", "\"\\t\""})
    void shouldRejectMissingOrBlankRoomCode(String code) throws IOException {
        String element = "{\n" + roomBody("Room A", roomBlock(code, "A"), "C01") + "}";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms[0].layout.room.code"), messages(failure));
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "1.5", "true", "false", "[]", "{}"})
    void shouldRejectNonTextualRoomCodeWithoutCoercion(String code) throws IOException {
        String element = "{\n" + roomBody("Room A", roomBlock(code, "A"), "C01") + "}";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("must be a string"), messages(failure));
    }

    @Test
    void shouldPreserveRoomCodeExactlyWithoutTrimmingOrNormalizing() throws IOException {
        Path path = write(site("Site", room("Room A", " ROOM-a ", "C01")));
        RoomScopedDatacenterDefinition scoped = loader().loadSite(path).rooms().getFirst();
        assertEquals(" ROOM-a ", scoped.roomCode().value());
        assertEquals(" ROOM-a ", scoped.definition().layout().room().code());
    }

    @Test
    void shouldKeepCodesDifferingOnlyInCaseDistinct() throws IOException {
        Path path = write(site("Site", room("Upper", "ROOM-A", "C01"), room("Lower", "room-a", "C01")));
        DatacenterSiteDefinition loaded = loader().loadSite(path);
        assertEquals(2, loaded.roomCount());
        assertTrue(loaded.findRoom(new RoomCode("ROOM-A")).isPresent());
        assertTrue(loaded.findRoom(new RoomCode("room-a")).isPresent());
    }

    @Test
    void shouldRejectDuplicatedRoomCodeNamingCodeAndPosition() throws IOException {
        Path path = write(site("Site", room("First", "ROOM-A", "C01"), room("Second", "ROOM-A", "C02")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains("ROOM-A"), message);
        assertTrue(message.contains("rooms[1]"), message);
        assertTrue(message.contains(path.toString()), message);
    }

    // 6. Failure reporting

    @Test
    void shouldReportTheSecondRoomWhenOnlyItIsInvalid() throws IOException {
        String broken = room("Room B", "ROOM-B", "C02").replace("\"racks\":", "\"rackz\":");
        Path path = write(site("Site", room("Room A", "ROOM-A", "C01"), broken));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains("rooms[1]"), message);
        assertTrue(message.contains("ROOM-B"), message);
        assertTrue(message.contains("rackz"), message);
        assertTrue(message.contains(path.toString()), message);
        assertNotNull(failure.getCause(), "the original failure must be preserved as the cause");
    }

    @Test
    void shouldReportTheIndexWhenTheCodeIsNotLegible() throws IOException {
        String broken = "{\n" + roomBody("Room B", roomBlock("123", "B"), "C02") + "}";
        Path path = write(site("Site", room("Room A", "ROOM-A", "C01"), broken));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertTrue(messages(failure).contains("rooms[1]"), messages(failure));
    }

    @Test
    void shouldNotReturnAPartialSiteWhenARoomIsInvalid() throws IOException {
        String broken = room("Room B", "ROOM-B", "C02").replace("\"slots\": [\"S01\", \"S02\"]", "\"slots\": 7");
        Path path = write(site("Site", room("Room A", "ROOM-A", "C01"), broken));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectMalformedJson() throws IOException {
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ ");
        assertThrows(DatacenterConfigException.class, () -> loader().load(path));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
    }

    @Test
    void shouldRejectMissingFileNamingThePath() {
        Path missing = tempDirectory.resolve("absent.json");
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(missing));
        assertTrue(messages(failure).contains(missing.toString()), messages(failure));
        assertNotNull(failure.getCause());
        assertThrows(DatacenterConfigException.class, () -> loader().load(missing));
    }

    @Test
    void shouldRejectNullPathOnBothMethods() {
        assertThrows(NullPointerException.class, () -> loader().load(null));
        assertThrows(NullPointerException.class, () -> loader().loadSite(null));
    }

    @Test
    void shouldExposeBothLoaderInterfaces() {
        JsonDatacenterConfigLoader instance = loader();
        assertSame(instance, (com.cpz.sim.datacenter.config.DatacenterConfigLoader) instance);
        assertSame(instance, (com.cpz.sim.datacenter.config.DatacenterSiteConfigLoader) instance);
    }

    // MS02a.1 — exception contract of the traditional adapter

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"   \"", "\"\\t\""})
    void shouldReportBlankRoomCodeOfATraditionalFileAsConfigurationError(String code) throws IOException {
        Path path = write(traditional("Traditional", roomBlock(code, "Main")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains(path.toString()), message);
        assertTrue(message.contains("code"), message);
        assertInstanceOf(IllegalArgumentException.class, failure.getCause(),
                "an adapter invariant must be preserved as the direct cause");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"   \"", "\"\\t\""})
    void shouldReportBlankNameOfATraditionalFileAsConfigurationError(String name) throws IOException {
        Path path = write(traditionalWithRawName(name, roomBlock(quoted("ROOM-A"), "Main")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains(path.toString()), message);
        assertTrue(message.contains("name"), message);
        assertInstanceOf(IllegalArgumentException.class, failure.getCause(),
                "an adapter invariant must be preserved as the direct cause");
    }

    @Test
    void shouldReportNullNameOfATraditionalFileAsConfigurationError() throws IOException {
        Path path = write(traditionalWithRawName("null", roomBlock(quoted("ROOM-A"), "Main")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains(path.toString()), message);
        assertTrue(message.contains("name"), message);
        assertNull(failure.getCause(), "a precondition checked here has no original failure to preserve");
    }

    @Test
    void shouldReportAbsentNameOfATraditionalFileThroughTheReader() throws IOException {
        Path path = write(traditionalWithRawName(null, roomBlock(quoted("ROOM-A"), "Main")));
        DatacenterConfigException failure =
                assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        String message = messages(failure);
        assertTrue(message.contains(path.toString()), message);
        assertTrue(message.contains("name"), message);
    }

    @Test
    void shouldDistinguishAConfigurationErrorFromANullJavaPath() throws IOException {
        Path path = write(traditionalWithRawName("null", roomBlock(quoted("ROOM-A"), "Main")));
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));
        assertThrows(NullPointerException.class, () -> loader().loadSite(null));
    }

    @Test
    void shouldKeepLoadBehaviourForTheSameTraditionalFiles() throws IOException {
        Path blankCode = write(traditional("Traditional", roomBlock(quoted("   "), "Main")));
        assertEquals("   ", loader().load(blankCode).layout().room().code());

        Path blankName = write(traditionalWithRawName("\"  \"", roomBlock(quoted("ROOM-A"), "Main")));
        assertEquals("  ", loader().load(blankName).name());

        Path nullName = write(traditionalWithRawName("null", roomBlock(quoted("ROOM-A"), "Main")));
        assertNull(loader().load(nullName).name());

        Path absentName = write(traditionalWithRawName(null, roomBlock(quoted("ROOM-A"), "Main")));
        assertThrows(DatacenterConfigException.class, () -> loader().load(absentName));
    }

    @Test
    void shouldKeepTheExplicitCodeAndApplyTheFallbackOnlyWhenAdmitted() throws IOException {
        Path explicit = write(traditional("Traditional", roomBlock(quoted("ROOM-A"), "Main")));
        assertEquals(new RoomCode("ROOM-A"), loader().loadSite(explicit).rooms().getFirst().roomCode());

        Path noRoomBlock = write(traditional("Traditional", ""));
        assertEquals(new RoomCode("ROOM-01"), loader().loadSite(noRoomBlock).rooms().getFirst().roomCode());

        Path nullCode = write(traditional("Traditional", roomBlock("null", "Main")));
        RoomScopedDatacenterDefinition adapted = loader().loadSite(nullCode).rooms().getFirst();
        assertEquals(new RoomCode("ROOM-01"), adapted.roomCode());
        assertEquals("Main", adapted.definition().layout().room().name());
    }

    @Test
    void shouldKeepTheStrictPathRejectingAMissingIdentity() throws IOException {
        String element = "{\n" + roomBody("Room A", "", "C01") + "}";
        Path path = write("{ \"name\": \"Site\", \"rooms\": [ " + element + " ] }");
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(path));

        String nullCode = "{\n" + roomBody("Room A", roomBlock("null", "A"), "C01") + "}";
        Path nullCodePath = write("{ \"name\": \"Site\", \"rooms\": [ " + nullCode + " ] }");
        assertThrows(DatacenterConfigException.class, () -> loader().loadSite(nullCodePath));
    }
}

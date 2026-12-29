package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.cpz.sim.datacenter.factory.SiteDatasetFixtures.START;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The assembled sessions of a run that replays workbooks, mixes them and generates the rest.
 *
 * <p>Each room keeps one model, one clock, one engine and the complete productive composition,
 * whatever its source is. What changes is only where its authoritative input comes from.
 *
 * @author CPZ
 */
class SiteDatasetSessionIntegrationTest {

    private static final Duration STEP = Duration.ofSeconds(1);
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final List<Integer> OFFSETS = List.of(0, 3, 6, 9);
    private static final Duration HOLD = Duration.ofSeconds(3);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");
    private static final long SEED = 1234L;

    private final DatacenterSiteSessionFactory factory = new DatacenterSiteSessionFactory();

    // Fixtures

    /** One room of a run: its declaration and, when it replays, its observations. */
    private record Room(DatacenterDefinition definition, RoomDatasetSource source,
                        CustomerDataset dataset) { }

    private static Room replayed(String code, DatacenterDataInputMode mode, double base) {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code, mode);
        return new Room(definition, SiteDatasetFixtures.replayOf(code, "MS08-" + code, mode, HOLD),
                SiteDatasetFixtures.datasetFor(definition, "MS08-" + code, base, OFFSETS, START,
                        COVERAGE_END, rows -> { }));
    }

    private static Room generated(String code, DatacenterDataInputMode mode,
            PowerInputGranularity power, TemperatureInputGranularity temperature) {
        return new Room(SiteDatasetFixtures.compositionRoom(code, mode, power, temperature),
                new SyntheticRoomSource(mode), null);
    }

    private static Room generated(String code, DatacenterDataInputMode mode) {
        return generated(code, mode, PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK);
    }

    private static DatacenterSiteDefinition site(List<Room> rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (Room room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room.definition()));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static SiteDatasetPlan plan(List<Room> rooms, int points) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Room room : rooms)
            entries.add(new SiteDatasetPlan.RoomEntry(
                    new RoomCode(room.definition().layout().room().code()), room.source()));
        return SiteDatasetPlan.of(START, points, STEP, entries);
    }

    private static SiteDatasetImport imported(SiteDatasetPlan plan, List<Room> rooms) {
        List<RoomDatasetImport> imports = new ArrayList<>();
        for (Room room : rooms)
            if (room.source() instanceof ReplayRoomSource replay)
                imports.add(SiteDatasetFixtures.importedFor(room.definition(), room.dataset(), replay));
        return SiteDatasetFixtures.site(plan, imports.toArray(RoomDatasetImport[]::new));
    }

    private Map<RoomCode, RoomSimulationSession> assemble(List<Room> rooms, int points) {
        SiteDatasetPlan plan = plan(rooms, points);
        return factory.create(plan.effectiveSite(site(rooms)), STEP, RoomSeedPolicy.of(SEED),
                imported(plan, rooms));
    }

    private static Server serverAt(RoomSimulationSession session, ServerLocation location) {
        return session.datacenter().getServers().stream()
                .filter(server -> server.getLocation().equals(location))
                .findFirst().orElseThrow();
    }

    private static DatasetRow observation(SiteDatasetImport imported, RoomCode room,
            ServerLocation server, int point) {
        return imported.of(room).orElseThrow().replay()
                .observationAt(server, imported.plan().queryAt(point));
    }

    // Both replay combinations

    @ParameterizedTest
    @CsvSource({"UTILIZATION_DRIVEN, POWER_DRIVEN", "POWER_DRIVEN, UTILIZATION_DRIVEN",
            "UTILIZATION_DRIVEN, UTILIZATION_DRIVEN", "POWER_DRIVEN, POWER_DRIVEN"})
    void everyCombinationOfServerModesReplaysItsOwnRoom(DatacenterDataInputMode first,
            DatacenterDataInputMode second) {
        List<Room> rooms = List.of(replayed("ROOM-01", first, 20), replayed("ROOM-02", second, 55));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(
                plan.effectiveSite(site(rooms)), STEP, RoomSeedPolicy.of(SEED), imported);

        for (int point = 1; point <= 4; point++) {
            sessions.values().forEach(RoomSimulationSession::step);
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                DatacenterDataInputMode mode = room.equals(ROOM_01) ? first : second;
                DatasetRow row = observation(imported, room, SHARED, point);
                Server server = serverAt(sessions.get(room), SHARED);
                if (mode == DatacenterDataInputMode.UTILIZATION_DRIVEN)
                    assertEquals(row.number("utilizationFraction"), server.getUtilization(), 1e-9,
                            room + " point " + point);
                else
                    assertEquals(row.number("electricalPowerWatts"), server.getCurrentPowerWatts(),
                            1e-3, room + " point " + point);
            }
        }
    }

    @Test
    void oneEngineAndTheCompleteCompositionPerRoom() {
        Map<RoomCode, RoomSimulationSession> sessions =
                assemble(List.of(replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                        replayed("ROOM-02", DatacenterDataInputMode.POWER_DRIVEN, 55)), 4);
        for (RoomSimulationSession session : sessions.values()) {
            DatacenterSimulationComposition composition = session.composition();
            assertEquals(0, session.currentTick().index());
            session.step();
            assertTrue(composition.coolingSnapshot().isPresent(), "room cooling is installed");
            assertTrue(composition.coupledThermalSnapshot().isPresent(), "coupled room air");
            assertEquals(1, session.currentTick().index());
            assertEquals(STEP, session.currentTick().deltaTime());
            DatacenterSimulationStepSnapshot captured = session.captureCurrentStep();
            assertEquals(1L, captured.tickIndex());
            assertTrue(captured.hasCoolingSnapshot(), "the room cooling capture is published");
            assertTrue(captured.hasRackCoolingSnapshot(), "the rack cooling capture is published");
            assertTrue(captured.coupledThermalSnapshot().isPresent(), "the coupled room capture");
        }
        // Two different sessions, two different models.
        assertNotSame(sessions.get(ROOM_01).datacenter(), sessions.get(ROOM_02).datacenter());
    }

    // The same location in two rooms

    @Test
    void theSameLocalLocationCarriesItsOwnRoomValues() {
        List<Room> rooms = List.of(replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                replayed("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN, 55));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(
                plan.effectiveSite(site(rooms)), STEP, RoomSeedPolicy.of(SEED), imported);

        // Both rooms install exactly the same local identities.
        Set<ServerLocation> first = new HashSet<>();
        sessions.get(ROOM_01).datacenter().getServers().forEach(s -> first.add(s.getLocation()));
        Set<ServerLocation> second = new HashSet<>();
        sessions.get(ROOM_02).datacenter().getServers().forEach(s -> second.add(s.getLocation()));
        assertEquals(first, second);

        sessions.values().forEach(RoomSimulationSession::step);
        assertEquals(0.20, serverAt(sessions.get(ROOM_01), SHARED).getUtilization(), 1e-9);
        assertEquals(0.55, serverAt(sessions.get(ROOM_02), SHARED).getUtilization(), 1e-9);
        assertNotEquals(serverAt(sessions.get(ROOM_01), SHARED).getCurrentPowerWatts(),
                serverAt(sessions.get(ROOM_02), SHARED).getCurrentPowerWatts());
    }

    @Test
    void theDistributedScenarioRepeatsOneHundredAndThirtyFiveLocationsAcrossItsTwoRooms() {
        DatacenterSiteDefinition scenario = new JsonDatacenterConfigLoader()
                .loadSite(Path.of("data", "config", "datacenter-multiroom.json"));
        Set<ServerLocation> first = locations(scenario.rooms().getFirst().definition());
        Set<ServerLocation> second = locations(scenario.rooms().get(1).definition());
        Set<ServerLocation> shared = new HashSet<>(first);
        shared.retainAll(second);
        assertEquals(843, first.size());
        assertEquals(192, second.size());
        assertEquals(135, shared.size());

        // Each room is replayed from its own observations, and every shared identity keeps the
        // values of the room it belongs to.
        List<Room> rooms = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            DatacenterDefinition definition = scenario.rooms().get(index).definition();
            String code = definition.layout().room().code();
            rooms.add(new Room(definition,
                    SiteDatasetFixtures.replayOf(code, "MS08-" + code,
                            DatacenterDataInputMode.UTILIZATION_DRIVEN,
                            index == 0 ? Duration.ofSeconds(3) : Duration.ofSeconds(2)),
                    SiteDatasetFixtures.datasetFor(definition, "MS08-" + code,
                            index == 0 ? 20 : 55,
                            index == 0 ? List.of(0, 3, 6, 9) : List.of(0, 2, 4, 6, 8, 10),
                            START, COVERAGE_END, values -> { })));
        }
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(
                plan.effectiveSite(scenario), STEP, RoomSeedPolicy.of(SEED), imported);
        sessions.values().forEach(RoomSimulationSession::step);

        int compared = 0;
        int offline = 0;
        for (ServerLocation location : shared) {
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                Server server = serverAt(sessions.get(room), location);
                double observed = observation(imported, room, location, 1)
                        .number("utilizationFraction");
                assertTrue(observed > 0.0, location.code());
                if (server.getStatus() == HardwareStatus.OFFLINE) {
                    // Its observation exists and was not consumed.
                    assertEquals(0.0, server.getUtilization(), location.code());
                    offline++;
                } else {
                    assertEquals(observed, server.getUtilization(), 1e-9,
                            room.value() + " " + location.code());
                }
            }
            compared++;
        }
        assertEquals(135, compared);
        assertTrue(offline > 0, "the distributed scenario installs offline servers");
    }

    private static Set<ServerLocation> locations(DatacenterDefinition definition) {
        Set<ServerLocation> locations = new HashSet<>();
        for (ServerDefinition server : definition.servers())
            locations.add(new ServerLocation(server.column(), server.rackCode(), server.slot()));
        return locations;
    }

    // Mixing recorded and generated rooms

    @Test
    void recordedAndGeneratedRoomsCoexistIncludingRackPowerAndAisleTemperature() {
        List<Room> rooms = List.of(
                replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                generated("ROOM-02", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.RACK, TemperatureInputGranularity.RACK),
                generated("ROOM-03", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE),
                generated("ROOM-04", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK));
        Map<RoomCode, RoomSimulationSession> sessions = assemble(rooms, 4);
        assertEquals(4, sessions.size());
        for (int point = 1; point <= 4; point++) sessions.values().forEach(RoomSimulationSession::step);
        for (RoomSimulationSession session : sessions.values())
            assertEquals(4, session.currentTick().index());
        // The fourth point asks for three seconds, which selects the second sample: 0.20 + 0.03.
        assertEquals(0.23, serverAt(sessions.get(ROOM_01), SHARED).getUtilization(), 1e-9);
    }

    @Test
    void aGeneratedRoomInsideAPlannedRunReproducesTheRunWithNoPlanAtAll() {
        List<Room> mixed = List.of(
                replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                generated("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN));
        Map<RoomCode, RoomSimulationSession> planned = assemble(mixed, 4);

        // The same room, same code, same seed policy, assembled with no plan at all.
        DatacenterSiteDefinition reference = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(
                        SiteDatasetFixtures.compositionRoom("ROOM-02",
                                DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        Map<RoomCode, RoomSimulationSession> unplanned =
                factory.create(reference, STEP, RoomSeedPolicy.of(SEED));

        for (int point = 1; point <= 4; point++) {
            planned.get(ROOM_02).step();
            unplanned.get(ROOM_02).step();
            SingleRoomEquivalence.assertSameStep(unplanned.get(ROOM_02).captureCurrentStep(),
                    planned.get(ROOM_02).captureCurrentStep(), "generated room at point " + point);
        }
    }

    // Reading costs nothing

    @Test
    void buildingInspectingAndCapturingConsumeNoObservation() {
        List<Room> rooms = List.of(replayed("ROOM-01", DatacenterDataInputMode.POWER_DRIVEN, 20));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        RoomSimulationSession session = factory.create(plan.effectiveSite(site(rooms)), STEP,
                RoomSeedPolicy.of(SEED), imported).get(ROOM_01);

        // Nothing advanced while building, and inspecting does not either.
        assertEquals(0, session.currentTick().index());
        assertThrows(IllegalStateException.class, session::captureCurrentStep);
        assertEquals(0, session.currentTick().index());

        session.step();
        DatacenterSimulationStepSnapshot once = session.captureCurrentStep();
        DatacenterSimulationStepSnapshot twice = session.captureCurrentStep();
        SingleRoomEquivalence.assertSameStep(once, twice, "two captures of the same step");
        assertEquals(1, session.currentTick().index());

        // The recorded source is stateless: the same tick selects the same row however often it is
        // read, and resetting it changes nothing.
        ReplayRoomInputSource source =
                new ReplayRoomInputSource(imported.of(ROOM_01).orElseThrow(), plan);
        Server server = serverAt(session, SHARED);
        double first = source.currentPowerWatts(server, session.currentTick());
        source.reset();
        assertEquals(first, source.currentPowerWatts(server, session.currentTick()));
        assertEquals(first, source.currentPowerWatts(server, session.currentTick()));
    }

    @Test
    void aTickOutsideTheGridIsRefusedByTheSource() {
        List<Room> rooms = List.of(replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20));
        SiteDatasetPlan plan = plan(rooms, 2);
        SiteDatasetImport imported = imported(plan, rooms);
        RoomSimulationSession session = factory.create(plan.effectiveSite(site(rooms)), STEP,
                RoomSeedPolicy.of(SEED), imported).get(ROOM_01);
        session.step();
        session.step();
        IllegalStateException beyond =
                assertThrows(IllegalStateException.class, session::step);
        assertTrue(beyond.getMessage().contains("outside the 2 points"), beyond.getMessage());
    }

    // The observation beside the result

    @Test
    void theObservationStaysAvailableBesideTheSimulatedResult() {
        List<Room> rooms = List.of(replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        RoomSimulationSession session = factory.create(plan.effectiveSite(site(rooms)), STEP,
                RoomSeedPolicy.of(SEED), imported).get(ROOM_01);
        session.step();

        DatasetRow observed = observation(imported, ROOM_01, SHARED, 1);
        Server server = serverAt(session, SHARED);
        // The recorded power is deliberately above the linear model, so the simulated figure and
        // the observed one are different numbers that both remain readable.
        assertEquals(0.20, observed.number("utilizationFraction"), 1e-9);
        assertEquals(150.0, observed.number("electricalPowerWatts"), 1e-9);
        assertEquals(0.20, server.getUtilization(), 1e-9);
        assertEquals(140.0, server.getCurrentPowerWatts(), 1e-3);
        assertNotEquals(observed.number("electricalPowerWatts"), server.getCurrentPowerWatts());
    }

    @Test
    void anOfflineServerKeepsItsObservationAndConsumesNothing() {
        DatacenterDefinition online =
                SiteDatasetFixtures.compositionRoom("ROOM-01", DatacenterDataInputMode.POWER_DRIVEN);
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : online.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(),
                    SHARED.equals(new ServerLocation(server.column(), server.rackCode(), server.slot()))
                            ? HardwareStatus.OFFLINE.name() : server.status(),
                    server.role(), server.workloadFactor()));
        DatacenterDefinition definition = new DatacenterDefinition(online.name(), online.layout(),
                online.serverModels(), servers, online.temperature(), online.health(),
                online.cooling(), online.dataInputMode(), online.powerInputGranularity(),
                online.temperatureInputGranularity(), online.roomAirTemperature(),
                online.rackCooling(), online.alertPolicy());

        Room room = new Room(definition,
                SiteDatasetFixtures.replayOf("ROOM-01", "MS08-ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, HOLD),
                SiteDatasetFixtures.datasetFor(definition, "MS08-ROOM-01", 20, OFFSETS, START,
                        COVERAGE_END, rows -> { }));
        SiteDatasetPlan plan = plan(List.of(room), 4);
        SiteDatasetImport imported = imported(plan, List.of(room));
        RoomSimulationSession session = factory.create(plan.effectiveSite(site(List.of(room))),
                STEP, RoomSeedPolicy.of(SEED), imported).get(ROOM_01);
        session.step();

        // Observed 150 W, nothing consumed, zero simulated.
        assertEquals(150.0, observation(imported, ROOM_01, SHARED, 1).number("electricalPowerWatts"),
                1e-9);
        assertEquals(0.0, serverAt(session, SHARED).getCurrentPowerWatts());
        assertEquals(0.0, serverAt(session, SHARED).getUtilization());
        assertEquals(HardwareStatus.OFFLINE, serverAt(session, SHARED).getStatus());
        // Its neighbours did consume theirs.
        Server neighbour = serverAt(session, new ServerLocation("C01", "R01", "S02"));
        assertTrue(neighbour.getCurrentPowerWatts() > 0.0);
    }

    // Isolation

    @Test
    void twoRunsOverTheSameObservationsShareNothingAndAgreeOnEverything() {
        List<Room> rooms = List.of(
                replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                generated("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport imported = imported(plan, rooms);
        DatacenterSiteDefinition effective = plan.effectiveSite(site(rooms));

        Map<RoomCode, RoomSimulationSession> one =
                factory.create(effective, STEP, RoomSeedPolicy.of(SEED), imported);
        Map<RoomCode, RoomSimulationSession> two =
                factory.create(effective, STEP, RoomSeedPolicy.of(SEED), imported);
        for (RoomCode room : List.of(ROOM_01, ROOM_02))
            assertNotSame(one.get(room).datacenter(), two.get(room).datacenter());

        // Advancing one run leaves the other at the origin.
        for (int point = 1; point <= 4; point++) one.values().forEach(RoomSimulationSession::step);
        two.values().forEach(session -> assertEquals(0, session.currentTick().index()));

        for (int point = 1; point <= 4; point++) {
            two.values().forEach(RoomSimulationSession::step);
            for (RoomCode room : List.of(ROOM_01, ROOM_02))
                if (point == 4)
                    SingleRoomEquivalence.assertSameStep(one.get(room).captureCurrentStep(),
                            two.get(room).captureCurrentStep(), room.value());
        }
    }

    @Test
    void aPlanThatReplaysARoomNobodyImportedIsRefused() {
        List<Room> rooms = List.of(replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20));
        SiteDatasetPlan plan = plan(rooms, 4);
        SiteDatasetImport empty = new SiteDatasetImport(plan, Map.of());
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> factory.create(plan.effectiveSite(site(rooms)), STEP,
                        RoomSeedPolicy.of(SEED), empty));
        assertTrue(refused.getMessage().contains("was not imported"), refused.getMessage());
    }

    @Test
    void theRunWithNoPlanIsUnchanged() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(SiteDatasetFixtures.compositionRoom(
                        "ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        Map<RoomCode, RoomSimulationSession> sessions =
                assertDoesNotThrow(() -> factory.create(site, STEP, RoomSeedPolicy.of(SEED)));
        assertEquals(1, sessions.size());
        assertDoesNotThrow(() -> sessions.get(ROOM_01).step());
    }
}

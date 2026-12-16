package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.config.validation.DatacenterSiteConfigValidator;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class DatacenterSiteSessionFactoryTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    private final DatacenterSiteSessionFactory factory = new DatacenterSiteSessionFactory();

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    /** A composition-ready room, distinguishable by its workload factor while repeating every location. */
    private static DatacenterDefinition room(
            String roomCode,
            DatacenterDataInputMode mode,
            PowerInputGranularity powerGranularity,
            TemperatureInputGranularity temperatureGranularity,
            float workloadFactor
    ) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        boolean coupled = mode != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), workloadFactor));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                mode, powerGranularity, temperatureGranularity,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private static DatacenterDefinition utilization(String roomCode, float workloadFactor) {
        return room(roomCode, DatacenterDataInputMode.UTILIZATION_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, workloadFactor);
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition(name, scoped);
    }

    /** Representative observable outcome of one room. */
    private static List<Double> outcome(RoomSimulationSession session) {
        List<Double> values = new ArrayList<>();
        values.add((double) session.datacenter().getTotalItPowerWatts());
        values.add(session.composition().energySystem().getConsumedEnergyWh());
        for (Server server : session.datacenter().getServers()) {
            values.add(server.getUtilization());
            values.add((double) server.getCurrentPowerWatts());
            values.add(session.composition().temperatureSystem()
                    .getThermalStateAt(server.getLocation()).getTemperatureCelsius());
        }
        return values;
    }

    // 1. The distributed scenario

    @Test
    void shouldAssembleTheScenarioInDeclarationOrderAtTickZero() {
        DatacenterSiteDefinition site = scenario();
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, RoomSeedPolicy.of(1234L));

        assertEquals(2, sessions.size());
        assertEquals(List.of(ROOM_01, ROOM_02), List.copyOf(sessions.keySet()));
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomSimulationSession session = entry.getValue();
            assertEquals(entry.getKey(), session.roomCode());
            assertEquals(0L, session.currentTick().index(), entry.getKey().value());
            assertEquals(Duration.ZERO, session.currentTick().elapsedTime(), entry.getKey().value());
            assertEquals(STEP, session.currentTick().deltaTime(), entry.getKey().value());
        }
    }

    @Test
    void shouldPairEachRoomWithItsOwnModel() {
        DatacenterSiteDefinition site = scenario();
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, RoomSeedPolicy.of(1234L));

        // The reference rooms differ in size, which is the observable difference that proves the pairing.
        for (RoomScopedDatacenterDefinition room : site.rooms()) {
            Datacenter model = sessions.get(room.roomCode()).datacenter();
            assertEquals(room.definition().layout().racks().size(), model.getRackCount(), room.roomCode().value());
            assertEquals(room.definition().servers().size(), model.getServerCount(), room.roomCode().value());
        }
        assertEquals(96, sessions.get(ROOM_01).datacenter().getRackCount());
        assertEquals(843, sessions.get(ROOM_01).datacenter().getServerCount());
        assertEquals(24, sessions.get(ROOM_02).datacenter().getRackCount());
        assertEquals(192, sessions.get(ROOM_02).datacenter().getServerCount());
    }

    @Test
    void shouldReturnAnUnmodifiableMap() {
        Map<RoomCode, RoomSimulationSession> sessions =
                factory.create(scenario(), STEP, RoomSeedPolicy.of(1234L));
        RoomSimulationSession any = sessions.values().iterator().next();
        assertThrows(UnsupportedOperationException.class, () -> sessions.put(new RoomCode("X"), any));
        assertThrows(UnsupportedOperationException.class, () -> sessions.remove(ROOM_01));
        assertThrows(UnsupportedOperationException.class, sessions::clear);
    }

    // 2. Non-alphabetical order and repeated local locations

    @Test
    void shouldPairByCodeWhenRoomsRepeatEveryLocalLocation() {
        // Same racks, same slots, same servers; only the code and the workload factor differ.
        DatacenterSiteDefinition site = site("Site",
                utilization("ROOM-Z", 0.25f), utilization("ROOM-A", 1.0f), utilization("ROOM-M", 1.5f));
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, RoomSeedPolicy.of(1234L));

        assertEquals(List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A"), new RoomCode("ROOM-M")),
                List.copyOf(sessions.keySet()), "iteration must follow declaration order");

        for (RoomSimulationSession session : sessions.values()) session.step();

        // The workload factor makes each room distinguishable even with identical locations.
        double z = sessions.get(new RoomCode("ROOM-Z")).datacenter().getTotalItPowerWatts();
        double a = sessions.get(new RoomCode("ROOM-A")).datacenter().getTotalItPowerWatts();
        double m = sessions.get(new RoomCode("ROOM-M")).datacenter().getTotalItPowerWatts();
        assertTrue(z < a, "ROOM-Z scales workload down, so it must draw less than ROOM-A");
        assertTrue(a < m, "ROOM-M scales workload up, so it must draw more than ROOM-A");
    }

    @Test
    void shouldKeepIdentityWhenTheDeclarationOrderChanges() {
        DatacenterDefinition z = utilization("ROOM-Z", 0.25f);
        DatacenterDefinition a = utilization("ROOM-A", 1.5f);

        Map<RoomCode, RoomSimulationSession> forward = factory.create(site("S", z, a), STEP, RoomSeedPolicy.of(1234L));
        Map<RoomCode, RoomSimulationSession> reversed = factory.create(site("S", a, z), STEP, RoomSeedPolicy.of(1234L));

        assertNotEquals(List.copyOf(forward.keySet()), List.copyOf(reversed.keySet()), "the order must differ");

        for (Map<RoomCode, RoomSimulationSession> sessions : List.of(forward, reversed))
            for (RoomSimulationSession session : sessions.values()) session.step();

        // Compared by room code, not by position, the outcome is the same.
        for (RoomCode code : List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A")))
            assertEquals(outcome(forward.get(code)), outcome(reversed.get(code)), code.value());
    }

    // 3. Single-room and heterogeneous sites

    @Test
    void shouldAssembleASiteOfOneRoom() {
        Map<RoomCode, RoomSimulationSession> sessions =
                factory.create(site("S", utilization("ROOM-A", 1.0f)), STEP, RoomSeedPolicy.of(1234L));
        assertEquals(1, sessions.size());
        assertEquals(0L, sessions.get(new RoomCode("ROOM-A")).currentTick().index());
    }

    @Test
    void shouldAssembleAHeterogeneousSiteCoveringEveryModeAndGranularity() {
        DatacenterSiteDefinition site = site("Mixed",
                utilization("ROOM-U", 1.0f),
                room("ROOM-PS", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-PR", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-TR", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-TA", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.AISLE, 1.0f));

        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, RoomSeedPolicy.of(1234L));
        assertEquals(5, sessions.size());

        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomSimulationSession session = entry.getValue();
            String label = entry.getKey().value();
            assertEquals(0L, session.currentTick().index(), label);
            session.step();
            assertEquals(1L, session.currentTick().index(), label);
            assertTrue(session.datacenter().getTotalItPowerWatts() > 0.0f, label);
        }
    }

    @Test
    void shouldAdvanceOneSessionWithoutDisturbingTheOthers() {
        DatacenterSiteDefinition site = site("S",
                utilization("ROOM-A", 1.0f), utilization("ROOM-B", 1.0f), utilization("ROOM-C", 1.0f));
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, RoomSeedPolicy.of(1234L));

        RoomCode advanced = new RoomCode("ROOM-B");
        List<RoomCode> untouched = List.of(new RoomCode("ROOM-A"), new RoomCode("ROOM-C"));
        Map<RoomCode, List<Double>> before = new java.util.LinkedHashMap<>();
        for (RoomCode code : untouched) before.put(code, outcome(sessions.get(code)));

        sessions.get(advanced).step();

        assertEquals(1L, sessions.get(advanced).currentTick().index());
        for (RoomCode code : untouched) {
            assertEquals(0L, sessions.get(code).currentTick().index(), code.value());
            assertEquals(before.get(code), outcome(sessions.get(code)), code.value());
        }
    }

    @Test
    void shouldBuildNewIndependentSessionsOnEveryCall() {
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f), utilization("ROOM-B", 1.0f));
        Map<RoomCode, RoomSimulationSession> first = factory.create(site, STEP, RoomSeedPolicy.of(1234L));
        Map<RoomCode, RoomSimulationSession> second = factory.create(site, STEP, RoomSeedPolicy.of(1234L));

        RoomCode code = new RoomCode("ROOM-A");
        assertNotSame(first.get(code), second.get(code));
        assertNotSame(first.get(code).datacenter(), second.get(code).datacenter());
        assertNotSame(first.get(code).composition(), second.get(code).composition());

        first.get(code).step();
        assertEquals(1L, first.get(code).currentTick().index());
        assertEquals(0L, second.get(code).currentTick().index(), "a later call must be untouched");

        // Reproducible: advancing the second call the same way lands on the same outcome.
        second.get(code).step();
        assertEquals(outcome(first.get(code)), outcome(second.get(code)));
    }

    // 4. Equivalence with sessions assembled by hand

    @Test
    void shouldMatchSessionsAssembledDirectlyWithDerivedAndOverriddenSeeds() {
        DatacenterDefinition a = utilization("ROOM-A", 1.25f);
        DatacenterDefinition b = utilization("ROOM-B", 0.75f);
        DatacenterSiteDefinition site = site("S", a, b);
        RoomSeedPolicy policy = RoomSeedPolicy.of(4321L, Map.of(new RoomCode("ROOM-B"), 1234L));

        Map<RoomCode, RoomSimulationSession> assembled = factory.create(site, STEP, policy);

        for (DatacenterDefinition definition : List.of(a, b)) {
            RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
            // Built by hand, the MS03b.1 + MS03b.2 way.
            Datacenter model = new DatacenterFactory().create(definition);
            RoomInputSources sources = new RoomInputSourceFactory().create(room, model, policy);
            RoomSimulationSession expected = new RoomSimulationSession(room, model, STEP,
                    sources.workloadSource(), sources.serverPowerInputSource());
            RoomSimulationSession actual = assembled.get(room.roomCode());

            for (int i = 0; i < 3; i++) {
                assertEquals(expected.step(), actual.step(), room.roomCode().value());
                assertEquals(outcome(expected), outcome(actual), room.roomCode().value());
            }
        }
    }

    @Test
    void shouldLetAnOverrideAffectOnlyItsOwnRoom() {
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f), utilization("ROOM-B", 1.0f));
        RoomCode a = new RoomCode("ROOM-A");
        RoomCode b = new RoomCode("ROOM-B");

        Map<RoomCode, RoomSimulationSession> derived = factory.create(site, STEP, RoomSeedPolicy.of(1234L));
        Map<RoomCode, RoomSimulationSession> overridden =
                factory.create(site, STEP, RoomSeedPolicy.of(1234L, Map.of(a, 987_654L)));

        for (Map<RoomCode, RoomSimulationSession> sessions : List.of(derived, overridden))
            for (RoomSimulationSession session : sessions.values()) session.step();

        assertNotEquals(outcome(derived.get(a)), outcome(overridden.get(a)), "the overridden room must change");
        assertEquals(outcome(derived.get(b)), outcome(overridden.get(b)), "the other room must not change");
    }

    @Test
    void shouldRejectOverridesOfRoomsTheSiteDoesNotDeclare() {
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L,
                Map.of(new RoomCode("ROOM-Z"), 1L, new RoomCode("ROOM-B"), 2L, new RoomCode("ROOM-A"), 3L));

        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> factory.create(site, STEP, policy));
        assertTrue(failure.getMessage().contains("ROOM-B"), failure.getMessage());
        assertTrue(failure.getMessage().contains("ROOM-Z"), failure.getMessage());
        // Deterministic order, and the declared room is not reported.
        assertTrue(failure.getMessage().indexOf("ROOM-B") < failure.getMessage().indexOf("ROOM-Z"),
                failure.getMessage());
        assertEquals(-1, failure.getMessage().indexOf("ROOM-A"), failure.getMessage());
    }

    @Test
    void shouldRejectAnUnknownOverrideEvenInASingleRoomSite() {
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L, Map.of(new RoomCode("room-a"), 1L));
        assertThrows(IllegalArgumentException.class, () -> factory.create(site, STEP, policy));
    }

    // 5. Invalid input and failures

    @Test
    void shouldRejectNullArgumentsAndNonPositiveStep() {
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        assertThrows(NullPointerException.class, () -> factory.create(null, STEP, policy));
        assertThrows(NullPointerException.class, () -> factory.create(site, null, policy));
        assertThrows(NullPointerException.class, () -> factory.create(site, STEP, null));
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1)))
            assertThrows(IllegalArgumentException.class, () -> factory.create(site, invalid, policy));
    }

    @Test
    void shouldPreserveTheSiteValidationDiagnostics() {
        DatacenterDefinition broken = new DatacenterDefinition("Broken",
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-B", "B"), null,
                        List.of(new com.cpz.sim.datacenter.config.definition.RackDefinition(
                                "R01", "C01", "ROW-01", List.of("S01")))),
                List.of(new com.cpz.sim.datacenter.config.definition.ServerModelDefinition(
                        "M1", "CPZ", "Demo", 100.0f, 300.0f)),
                List.of(new ServerDefinition("C01", "R01", "S99", "M1", "OK",
                        ServerRole.GENERAL_PURPOSE, 1.0f)));
        DatacenterSiteDefinition site = site("S", utilization("ROOM-A", 1.0f), broken);

        DatacenterConfigValidationException expected = assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterSiteConfigValidator().validate(site));
        DatacenterConfigValidationException actual = assertThrows(DatacenterConfigValidationException.class,
                () -> factory.create(site, STEP, RoomSeedPolicy.of(1234L)));
        assertEquals(expected.getMessage(), actual.getMessage());
        assertTrue(actual.getMessage().contains("rooms[1] (room code 'ROOM-B')"), actual.getMessage());
    }

    @Test
    void shouldReportAssemblyFailureOfALaterRoomWithItsContext() {
        // Valid for MS03a: a definition without cooling builds a model, but the interactive
        // composition rejects it, so the failure appears while assembling this room.
        DatacenterDefinition withCooling = utilization("ROOM-A", 1.0f);
        DatacenterDefinition withoutCooling = new DatacenterDefinition(withCooling.name(),
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-B", "B"),
                        withCooling.layout().hotAisles(), withCooling.layout().racks()),
                withCooling.serverModels(), withCooling.servers(), withCooling.temperature(),
                withCooling.health(), null, withCooling.dataInputMode(), withCooling.powerInputGranularity(),
                withCooling.temperatureInputGranularity(), null, null, withCooling.alertPolicy());
        DatacenterSiteDefinition site = site("S", withCooling, withoutCooling);

        // MS03a accepts it: the model builds.
        assertDoesNotThrow(() -> new DatacenterSiteFactory().create(site));

        DatacenterBuildException failure = assertThrows(DatacenterBuildException.class,
                () -> factory.create(site, STEP, RoomSeedPolicy.of(1234L)));
        assertTrue(failure.getMessage().contains("rooms[1]"), failure.getMessage());
        assertTrue(failure.getMessage().contains("ROOM-B"), failure.getMessage());
        assertTrue(failure.getMessage().contains("cooling"), failure.getMessage());
        assertNotSame(null, failure.getCause());
        assertSame(IllegalArgumentException.class, failure.getCause().getClass());
        // The cause is not wrapped twice.
        assertEquals(null, failure.getCause().getCause());

        // A later valid call still works.
        Map<RoomCode, RoomSimulationSession> sessions = assertDoesNotThrow(() ->
                factory.create(site("S", withCooling), STEP, RoomSeedPolicy.of(1234L)));
        assertEquals(1, sessions.size());
    }
}

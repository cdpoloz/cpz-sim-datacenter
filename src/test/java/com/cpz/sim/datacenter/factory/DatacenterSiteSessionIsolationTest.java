package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.system.RackCoolingSystem;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural isolation between the sessions a site assembles.
 *
 * <p>Every room under test is compared against a <b>control session</b> built separately from the same
 * definition, step and effective seed. The control is never the session under test, and no physical
 * formula is reimplemented here: two real runs are contrasted, room by room and server by server.
 *
 * <p>State is captured as immutable {@link RoomObservation} values before each intervention, so no
 * mutable reference is ever kept as "the previous state". Comparisons use exact equality, because every
 * traversal is deterministic and both sides run the same code on the same inputs.
 *
 * @author CPZ
 */
class DatacenterSiteSessionIsolationTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long GLOBAL_SEED = 1234L;

    private final DatacenterSiteSessionFactory factory = new DatacenterSiteSessionFactory();

    // ---------------------------------------------------------------- observations

    private record ServerObservation(
            String location, String status, double utilization, double powerWatts,
            double temperatureCelsius, String alertReasons, String thermalAlertLevel) { }

    private record UnitObservation(String code, boolean enabled, double electricalPowerWatts) { }

    private record ZoneObservation(String code, double inletAirTemperatureCelsius,
                                   double generatedHeatWatts, double usedCoolingCapacityWatts) { }

    /** Everything observable about one room at one instant, captured by value. */
    private record RoomObservation(
            long tickIndex, double elapsedSeconds, double deltaSeconds,
            double itPowerWatts, double energyWh,
            List<ServerObservation> servers,
            boolean hasCooling, long coolingTickIndex, double coolingPowerWatts,
            List<UnitObservation> coolingUnits, List<ZoneObservation> coolingZones,
            boolean hasCoupled, double roomAirTemperatureCelsius, double removedHeatJoules,
            boolean hasRackCooling, List<UnitObservation> rackCoolingUnits) { }

    private static RoomObservation observe(RoomSimulationSession session) {
        var tick = session.currentTick();
        var composition = session.composition();
        List<ServerObservation> servers = new ArrayList<>();
        for (Server server : session.datacenter().getServers()) {
            var health = composition.healthSystem().getHealthStateAt(server.getLocation());
            servers.add(new ServerObservation(
                    server.getLocation().code(),
                    server.getStatus().name(),
                    server.getUtilization(),
                    server.getCurrentPowerWatts(),
                    composition.temperatureSystem().getThermalStateAt(server.getLocation())
                            .getTemperatureCelsius(),
                    String.join(",", new TreeSet<>(health.getAlertReasons().stream().map(Enum::name).toList())),
                    health.getThermalAlertLevel().name()));
        }

        Optional<CoolingSnapshot> cooling = composition.coolingSnapshot();
        List<UnitObservation> coolingUnits = new ArrayList<>();
        List<ZoneObservation> coolingZones = new ArrayList<>();
        cooling.ifPresent(snapshot -> {
            for (CoolingUnitSnapshot unit : snapshot.units())
                coolingUnits.add(new UnitObservation(unit.unitCode(), unit.enabled(),
                        unit.currentElectricalPowerWatts()));
            for (CoolingZoneSnapshot zone : snapshot.zones())
                coolingZones.add(new ZoneObservation(zone.zoneCode(), zone.inletAirTemperatureCelsius(),
                        zone.generatedHeatWatts(), zone.usedCoolingCapacityWatts()));
        });

        Optional<CoupledRoomThermalSnapshot> coupled = composition.coupledThermalSnapshot();
        Optional<RackCoolingSystem> rackCooling = composition.rackCoolingSystem();
        List<UnitObservation> rackUnits = new ArrayList<>();
        rackCooling.ifPresent(system -> system.configuration().units().forEach(unit ->
                rackUnits.add(new UnitObservation(unit.code(), system.isEnabled(unit.code()),
                        system.currentElectricalPowerWatts(unit.code())))));

        return new RoomObservation(
                tick.index(), tick.elapsedSeconds(), tick.deltaSeconds(),
                session.datacenter().getTotalItPowerWatts(),
                composition.energySystem().getConsumedEnergyWh(),
                List.copyOf(servers),
                cooling.isPresent(),
                cooling.map(CoolingSnapshot::tickIndex).orElse(-1L),
                cooling.map(CoolingSnapshot::totalElectricalPowerWatts).orElse(Double.NaN),
                List.copyOf(coolingUnits), List.copyOf(coolingZones),
                coupled.isPresent(),
                coupled.map(snapshot -> snapshot.roomAir().temperatureCelsius()).orElse(Double.NaN),
                coupled.map(CoupledRoomThermalSnapshot::removedHeatJoules).orElse(Double.NaN),
                rackCooling.isPresent(), List.copyOf(rackUnits));
    }

    // ---------------------------------------------------------------- fixtures

    private static DatacenterDefinition room(
            String roomCode, DatacenterDataInputMode mode, PowerInputGranularity power,
            TemperatureInputGranularity temperature, float workloadFactor,
            List<HotAisleDefinition> hotAisles) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        boolean coupled = mode != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), workloadFactor));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        hotAisles == null ? base.layout().hotAisles() : hotAisles, base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                mode, power, temperature,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private static DatacenterDefinition utilization(String roomCode, float workloadFactor) {
        return room(roomCode, DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, workloadFactor, null);
    }

    private static DatacenterDefinition powerRack(String roomCode) {
        return room(roomCode, DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                TemperatureInputGranularity.RACK, 1.0f, null);
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition(name, scoped);
    }

    /**
     * Builds an independent control session for one room, from the same definition, step and effective
     * seed, with its own model and its own sources.
     */
    private static RoomSimulationSession control(DatacenterDefinition definition, RoomSeedPolicy policy) {
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
        Datacenter model = new DatacenterFactory().create(definition);
        RoomInputSources sources = new RoomInputSourceFactory().create(room, model, policy);
        return new RoomSimulationSession(room, model, STEP,
                sources.workloadSource(), sources.serverPowerInputSource());
    }

    private static String where(RoomCode room, long tick) {
        return room.value() + " at local tick " + tick;
    }

    // ---------------------------------------------------------------- 2 and 3: uneven advance

    @Test
    void shouldMatchItsOwnControlUnderUnevenAdvanceAcrossEveryMode() {
        Map<String, DatacenterDefinition> definitions = new LinkedHashMap<>();
        definitions.put("ROOM-U", utilization("ROOM-U", 1.0f));
        definitions.put("ROOM-PS", room("ROOM-PS", DatacenterDataInputMode.POWER_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.0f, null));
        definitions.put("ROOM-PR", powerRack("ROOM-PR"));
        definitions.put("ROOM-TR", room("ROOM-TR", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.0f, null));
        definitions.put("ROOM-TA", room("ROOM-TA", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE, 1.0f, null));

        RoomSeedPolicy policy = RoomSeedPolicy.of(GLOBAL_SEED);
        DatacenterSiteDefinition site = site("Mixed", definitions.values().toArray(DatacenterDefinition[]::new));
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, policy);

        Map<RoomCode, RoomSimulationSession> controls = new LinkedHashMap<>();
        definitions.values().forEach(definition ->
                controls.put(new RoomCode(definition.layout().room().code()), control(definition, policy)));

        // A deterministic, deliberately uneven schedule: bursts, pauses after state has accumulated,
        // and resumptions. Every room ends with at least five local ticks.
        List<String> schedule = List.of(
                "ROOM-U", "ROOM-U", "ROOM-U",
                "ROOM-PS", "ROOM-PR", "ROOM-PR",
                "ROOM-U", "ROOM-U",                       // ROOM-PS and ROOM-TR paused with state
                "ROOM-TR", "ROOM-TA", "ROOM-TA",
                "ROOM-PS", "ROOM-PS", "ROOM-PS", "ROOM-PS",
                "ROOM-PR", "ROOM-PR", "ROOM-PR",
                "ROOM-TR", "ROOM-TR", "ROOM-TR", "ROOM-TR",
                "ROOM-TA", "ROOM-TA", "ROOM-TA",
                "ROOM-U", "ROOM-U");                      // resumption after a long pause

        for (String advancing : schedule) {
            RoomCode code = new RoomCode(advancing);
            // Capture the others by value before the intervention.
            Map<RoomCode, RoomObservation> othersBefore = new LinkedHashMap<>();
            sessions.forEach((room, session) -> {
                if (!room.equals(code)) othersBefore.put(room, observe(session));
            });

            sessions.get(code).step();
            controls.get(code).step();

            assertEquals(observe(controls.get(code)), observe(sessions.get(code)),
                    where(code, sessions.get(code).currentTick().index()));
            othersBefore.forEach((room, before) ->
                    assertEquals(before, observe(sessions.get(room)),
                            "advancing " + code.value() + " disturbed " + room.value()));
        }

        sessions.forEach((room, session) ->
                assertTrue(session.currentTick().index() >= 5, where(room, session.currentTick().index())));
        // The schedule really was uneven.
        assertNotEquals(sessions.get(new RoomCode("ROOM-U")).currentTick().index(),
                sessions.get(new RoomCode("ROOM-TA")).currentTick().index());
    }

    // ---------------------------------------------------------------- 4: controlled interference

    @Test
    void shouldIsolateAnOfflineServerInPowerDrivenRack() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(GLOBAL_SEED,
                Map.of(new RoomCode("ROOM-A"), 42L, new RoomCode("ROOM-B"), 42L));
        DatacenterDefinition a = powerRack("ROOM-A");
        DatacenterDefinition b = powerRack("ROOM-B");
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site("S", a, b), STEP, shared);
        RoomSimulationSession controlA = control(a, shared);
        RoomSimulationSession controlB = control(b, shared);
        RoomSimulationSession untouchedA = control(a, shared);

        RoomCode codeA = new RoomCode("ROOM-A");
        RoomCode codeB = new RoomCode("ROOM-B");

        // The two rooms repeat every local identifier and share the seed: trajectories coincide first.
        for (int i = 0; i < 2; i++) {
            sessions.get(codeA).step();
            sessions.get(codeB).step();
            controlA.step();
            controlB.step();
            untouchedA.step();
            assertEquals(serversOf(observe(sessions.get(codeA))), serversOf(observe(sessions.get(codeB))),
                    "equivalent rooms with a shared seed must coincide at tick " + i);
        }

        // Take one server offline in A, leaving other online servers in its rack. Same change on the
        // control, nothing on the untouched reference.
        Server inSession = onlineServerOfBusiestRack(sessions.get(codeA).datacenter());
        Server inControl = controlA.datacenter().getServer(inSession.getLocation()).orElseThrow();
        assertTrue(sessions.get(codeA).datacenter().getServers(inSession.getLocation().rackLocation()).stream()
                .filter(server -> server.getStatus() != HardwareStatus.OFFLINE).count() > 1,
                "the rack must keep other online servers");
        inSession.setStatus(HardwareStatus.OFFLINE);
        inControl.setStatus(HardwareStatus.OFFLINE);

        for (int tick = 3; tick <= 6; tick++) {
            RoomObservation bBefore = observe(sessions.get(codeB));
            sessions.get(codeA).step();
            controlA.step();
            untouchedA.step();
            sessions.get(codeB).step();
            controlB.step();

            assertEquals(observe(controlA), observe(sessions.get(codeA)), where(codeA, tick));
            assertEquals(observe(controlB), observe(sessions.get(codeB)), where(codeB, tick));
            assertNotEquals(bBefore, observe(sessions.get(codeB)), "B must keep advancing on its own");
            // A really responded to the intervention.
            assertNotEquals(serversOf(observe(untouchedA)), serversOf(observe(sessions.get(codeA))),
                    "the offline server must change A against an untouched reference at tick " + tick);
        }
    }

    @Test
    void shouldIsolateACoolingInterventionInACoupledRoom() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(GLOBAL_SEED,
                Map.of(new RoomCode("ROOM-A"), 7L, new RoomCode("ROOM-B"), 7L));
        DatacenterDefinition a = utilization("ROOM-A", 1.0f);
        DatacenterDefinition b = utilization("ROOM-B", 1.0f);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site("S", a, b), STEP, shared);
        RoomSimulationSession controlA = control(a, shared);
        RoomSimulationSession controlB = control(b, shared);
        RoomSimulationSession untouchedA = control(a, shared);

        RoomCode codeA = new RoomCode("ROOM-A");
        RoomCode codeB = new RoomCode("ROOM-B");

        for (int i = 0; i < 2; i++) {
            sessions.get(codeA).step();
            sessions.get(codeB).step();
            controlA.step();
            controlB.step();
            untouchedA.step();
        }
        assertEquals(serversOf(observe(sessions.get(codeA))), serversOf(observe(sessions.get(codeB))));
        assertTrue(observe(sessions.get(codeA)).hasCoupled(), "the room-air model must participate");
        assertTrue(observe(sessions.get(codeA)).hasRackCooling(), "rack cooling must participate");

        // Switch one room-cooling unit of A, and the same one on its control, through the existing API.
        // The fixture starts its room units disabled, so the available intervention is to enable one.
        String unitCode = sessions.get(codeA).composition().coolingSystem().configuration().units().stream()
                .filter(unit -> !sessions.get(codeA).composition().coolingSystem().isEnabled(unit.code()))
                .map(unit -> unit.code()).findFirst().orElseThrow();
        boolean enabledInB = sessions.get(codeB).composition().coolingSystem().isEnabled(unitCode);
        sessions.get(codeA).composition().coolingSystem().setEnabled(unitCode, true);
        controlA.composition().coolingSystem().setEnabled(unitCode, true);

        // The same unit code exists in B and must stay untouched: local codes repeat across rooms.
        assertEquals(enabledInB, sessions.get(codeB).composition().coolingSystem().isEnabled(unitCode),
                "switching a unit in A must not reach the same code in B");

        for (int tick = 3; tick <= 6; tick++) {
            RoomObservation bBefore = observe(sessions.get(codeB));
            sessions.get(codeA).step();
            controlA.step();
            untouchedA.step();
            assertEquals(observe(controlA), observe(sessions.get(codeA)), where(codeA, tick));
            assertEquals(bBefore, observe(sessions.get(codeB)), "B must not move while only A advances");

            sessions.get(codeB).step();
            controlB.step();
            assertEquals(observe(controlB), observe(sessions.get(codeB)), where(codeB, tick));
        }
        assertNotEquals(observe(untouchedA).coolingPowerWatts(), observe(sessions.get(codeA)).coolingPowerWatts(),
                "switching a room-cooling unit must change A's cooling power");
    }

    // ---------------------------------------------------------------- 5: local configuration

    @Test
    void shouldHonourEachRoomWorkloadFactorWithASharedSeed() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(GLOBAL_SEED,
                Map.of(new RoomCode("ROOM-LOW"), 99L, new RoomCode("ROOM-HIGH"), 99L));
        DatacenterDefinition low = utilization("ROOM-LOW", 0.25f);
        DatacenterDefinition high = utilization("ROOM-HIGH", 1.5f);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site("S", low, high), STEP, shared);
        RoomSimulationSession controlLow = control(low, shared);
        RoomSimulationSession controlHigh = control(high, shared);

        for (int tick = 1; tick <= 4; tick++) {
            sessions.values().forEach(RoomSimulationSession::step);
            controlLow.step();
            controlHigh.step();
            assertEquals(observe(controlLow), observe(sessions.get(new RoomCode("ROOM-LOW"))),
                    where(new RoomCode("ROOM-LOW"), tick));
            assertEquals(observe(controlHigh), observe(sessions.get(new RoomCode("ROOM-HIGH"))),
                    where(new RoomCode("ROOM-HIGH"), tick));
        }
        // The chosen factors really produce an observable difference despite the shared seed.
        assertTrue(observe(sessions.get(new RoomCode("ROOM-LOW"))).itPowerWatts()
                        < observe(sessions.get(new RoomCode("ROOM-HIGH"))).itPowerWatts(),
                "a lower workload factor must draw less IT power");
    }

    @Test
    void shouldHonourEachRoomHotAisleMappingInAisleDrivenRooms() {
        // Two valid mappings of the same two columns. If a room used the other room's mapping, the
        // observed aisle temperatures would swap.
        List<HotAisleDefinition> straight =
                List.of(new HotAisleDefinition("HA01", List.of("C01")), new HotAisleDefinition("HA02", List.of("C02")));
        List<HotAisleDefinition> crossed =
                List.of(new HotAisleDefinition("HA02", List.of("C01")), new HotAisleDefinition("HA01", List.of("C02")));

        DatacenterDefinition a = room("ROOM-A", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE, 1.0f, straight);
        DatacenterDefinition b = room("ROOM-B", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE, 1.0f, crossed);

        RoomSeedPolicy policy = RoomSeedPolicy.of(GLOBAL_SEED);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site("S", a, b), STEP, policy);
        RoomSimulationSession controlA = control(a, policy);
        RoomSimulationSession controlB = control(b, policy);

        for (int tick = 1; tick <= 4; tick++) {
            sessions.values().forEach(RoomSimulationSession::step);
            controlA.step();
            controlB.step();
            assertEquals(observe(controlA), observe(sessions.get(new RoomCode("ROOM-A"))),
                    where(new RoomCode("ROOM-A"), tick));
            assertEquals(observe(controlB), observe(sessions.get(new RoomCode("ROOM-B"))),
                    where(new RoomCode("ROOM-B"), tick));
        }
        // The control that proves the mappings are distinguishable at all.
        assertNotEquals(serversOf(observe(sessions.get(new RoomCode("ROOM-A")))),
                serversOf(observe(sessions.get(new RoomCode("ROOM-B")))),
                "swapped aisle mappings must be observable; otherwise this test proves nothing");
    }

    // ---------------------------------------------------------------- 6: identity and rebuild

    @Test
    void shouldNotShareAnyMutableComponentBetweenRooms() {
        Map<RoomCode, RoomSimulationSession> sessions =
                factory.create(site("S", utilization("ROOM-A", 1.0f), utilization("ROOM-B", 1.0f)),
                        STEP, RoomSeedPolicy.of(GLOBAL_SEED));
        RoomSimulationSession a = sessions.get(new RoomCode("ROOM-A"));
        RoomSimulationSession b = sessions.get(new RoomCode("ROOM-B"));

        assertNotSame(a, b);
        assertNotSame(a.datacenter(), b.datacenter());
        assertNotSame(a.composition(), b.composition());
        assertNotSame(a.composition().energySystem(), b.composition().energySystem());
        assertNotSame(a.composition().healthSystem(), b.composition().healthSystem());
        assertNotSame(a.composition().temperatureSystem(), b.composition().temperatureSystem());
        assertNotSame(a.composition().coolingSystem(), b.composition().coolingSystem());
        assertTrue(a.composition().rackCoolingSystem().isPresent());
        assertNotSame(a.composition().rackCoolingSystem().orElseThrow(),
                b.composition().rackCoolingSystem().orElseThrow());
        assertTrue(a.composition().coupledRoomSystem().isPresent());
        assertNotSame(a.composition().coupledRoomSystem().orElseThrow(),
                b.composition().coupledRoomSystem().orElseThrow());

        // Servers at equal local locations are different objects.
        for (Server server : a.datacenter().getServers())
            assertNotSame(server, b.datacenter().getServer(server.getLocation()).orElseThrow(),
                    server.getLocation().code());
    }

    @Test
    void shouldRebuildACleanSiteWithoutDisturbingTheAdvancedOne() {
        DatacenterDefinition a = utilization("ROOM-A", 1.0f);
        DatacenterDefinition b = utilization("ROOM-B", 1.0f);
        DatacenterSiteDefinition site = site("S", a, b);
        RoomSeedPolicy policy = RoomSeedPolicy.of(GLOBAL_SEED);

        Map<RoomCode, RoomSimulationSession> first = factory.create(site, STEP, policy);
        for (int i = 0; i < 3; i++) first.values().forEach(RoomSimulationSession::step);
        // Alter the advanced site, so a shared component would be visible in the rebuild.
        first.get(new RoomCode("ROOM-A")).datacenter().getServers().getFirst().setStatus(HardwareStatus.OFFLINE);
        Map<RoomCode, RoomObservation> advanced = new LinkedHashMap<>();
        first.forEach((room, session) -> advanced.put(room, observe(session)));

        Map<RoomCode, RoomSimulationSession> second = factory.create(site, STEP, policy);
        second.forEach((room, session) -> {
            assertEquals(0L, session.currentTick().index(), room.value());
            assertEquals(0.0, session.composition().energySystem().getConsumedEnergyWh(), room.value());
            assertEquals(Optional.empty(), session.composition().coolingSnapshot(), room.value());
            session.datacenter().getServers().forEach(server ->
                    assertNotEquals(HardwareStatus.OFFLINE, server.getStatus(), room.value()));
        });
        // The first site is untouched by the rebuild.
        first.forEach((room, session) -> assertEquals(advanced.get(room), observe(session), room.value()));

        // Reproducible: driving the fresh site the same way lands on the same place as a control.
        RoomSimulationSession controlB = control(b, policy);
        for (int i = 0; i < 3; i++) {
            second.get(new RoomCode("ROOM-B")).step();
            controlB.step();
        }
        assertEquals(observe(controlB), observe(second.get(new RoomCode("ROOM-B"))));
    }

    @Test
    void shouldMatchIsolatedControlsForTheDistributedScenarioRooms() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        RoomSeedPolicy policy = RoomSeedPolicy.of(GLOBAL_SEED);
        Map<RoomCode, RoomSimulationSession> sessions = factory.create(site, STEP, policy);

        Map<RoomCode, RoomSimulationSession> controls = new LinkedHashMap<>();
        site.rooms().forEach(room -> controls.put(room.roomCode(), control(room.definition(), policy)));

        // Deliberately uneven: ROOM-01 runs ahead before ROOM-02 moves at all.
        RoomCode first = site.rooms().getFirst().roomCode();
        RoomCode second = site.rooms().get(1).roomCode();
        for (int tick = 1; tick <= 2; tick++) {
            RoomObservation secondBefore = observe(sessions.get(second));
            sessions.get(first).step();
            controls.get(first).step();
            assertEquals(observe(controls.get(first)), observe(sessions.get(first)), where(first, tick));
            assertEquals(secondBefore, observe(sessions.get(second)), second.value() + " must stay put");
        }
        for (int tick = 1; tick <= 2; tick++) {
            sessions.get(second).step();
            controls.get(second).step();
            assertEquals(observe(controls.get(second)), observe(sessions.get(second)), where(second, tick));
        }
        assertEquals(2L, sessions.get(first).currentTick().index());
        assertEquals(2L, sessions.get(second).currentTick().index());
    }

    // ---------------------------------------------------------------- helpers

    private static List<ServerObservation> serversOf(RoomObservation observation) {
        return observation.servers();
    }

    /** An online server of a rack that keeps other online servers, for a contained intervention. */
    private static Server onlineServerOfBusiestRack(Datacenter datacenter) {
        for (Server server : datacenter.getServers()) {
            if (server.getStatus() == HardwareStatus.OFFLINE) continue;
            long online = datacenter.getServers(server.getLocation().rackLocation()).stream()
                    .filter(candidate -> candidate.getStatus() != HardwareStatus.OFFLINE).count();
            if (online > 1) return server;
        }
        throw new AssertionError("no rack keeps more than one online server");
    }
}

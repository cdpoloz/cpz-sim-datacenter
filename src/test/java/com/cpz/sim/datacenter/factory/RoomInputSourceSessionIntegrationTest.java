package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The seeded sources driving real {@link RoomSimulationSession} ticks.
 *
 * @author CPZ
 */
class RoomInputSourceSessionIntegrationTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofMinutes(1);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");

    private final RoomInputSourceFactory sources = new RoomInputSourceFactory();

    /** The five admitted combinations of input mode and granularity. */
    private record Case(String label, DatacenterDataInputMode mode,
                        PowerInputGranularity power, TemperatureInputGranularity temperature) { }

    private static List<Case> cases() {
        return List.of(
                new Case("UTILIZATION_DRIVEN", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK),
                new Case("POWER_DRIVEN/SERVER", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK),
                new Case("POWER_DRIVEN/RACK", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.RACK, TemperatureInputGranularity.RACK),
                new Case("TEMPERATURE_DRIVEN/RACK", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK),
                new Case("TEMPERATURE_DRIVEN/AISLE", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE));
    }

    private static DatacenterDefinition definition(String roomCode, Case scenario) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        boolean coupled = scenario.mode() != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                scenario.mode(), scenario.power(), scenario.temperature(),
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private RoomSimulationSession session(DatacenterDefinition definition, RoomSeedPolicy policy) {
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);
        Datacenter datacenter = new DatacenterFactory().create(definition);
        RoomInputSources inputs = sources.create(room, datacenter, policy);
        return new RoomSimulationSession(room, datacenter, STEP,
                inputs.workloadSource(), inputs.serverPowerInputSource());
    }

    /** Representative observable outcome of one room after a step. */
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

    @Test
    void shouldStepEveryModeAndGranularityWithSeededSources() {
        for (Case scenario : cases()) {
            RoomSimulationSession session = session(definition("ROOM-A", scenario), RoomSeedPolicy.of(1234L));
            assertEquals(0L, session.currentTick().index(), scenario.label());

            session.step();

            assertEquals(1L, session.currentTick().index(), scenario.label());
            assertTrue(session.datacenter().getTotalItPowerWatts() > 0.0f, scenario.label());
            assertTrue(session.composition().energySystem().getConsumedEnergyWh() > 0.0, scenario.label());
            for (Server server : session.datacenter().getServers())
                assertTrue(session.composition().temperatureSystem()
                        .getThermalStateAt(server.getLocation()).getTemperatureCelsius() > 0.0, scenario.label());
        }
    }

    @Test
    void shouldIsolateTwoRoomsAcrossEveryModeAndGranularity() {
        for (Case scenario : cases()) {
            RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
            RoomSimulationSession first = session(definition("ROOM-A", scenario), policy);
            RoomSimulationSession second = session(definition("ROOM-B", scenario), policy);

            List<Double> secondBefore = outcome(second);
            first.step();

            assertEquals(1L, first.currentTick().index(), scenario.label());
            assertEquals(0L, second.currentTick().index(), scenario.label());
            assertEquals(secondBefore, outcome(second), scenario.label());

            second.step();
            assertEquals(1L, first.currentTick().index(), scenario.label());
            assertEquals(1L, second.currentTick().index(), scenario.label());
        }
    }

    @Test
    void shouldLetTheSeedChangeTheOutcomeOfTheSeededModes() {
        // Only the modes that consume the seed may diverge; the temperature-driven ones must not.
        for (Case scenario : cases()) {
            RoomSimulationSession withDerived = session(definition("ROOM-A", scenario), RoomSeedPolicy.of(1234L));
            RoomSimulationSession withOverride = session(definition("ROOM-A", scenario),
                    RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 987_654L)));
            for (int i = 0; i < 3; i++) {
                withDerived.step();
                withOverride.step();
            }
            if (scenario.mode() == DatacenterDataInputMode.TEMPERATURE_DRIVEN)
                assertEquals(outcome(withDerived), outcome(withOverride),
                        scenario.label() + " must ignore the seed");
            else
                assertNotEquals(outcome(withDerived), outcome(withOverride),
                        scenario.label() + " must depend on the seed");
        }
    }

    @Test
    void shouldReproduceTheSameRunWithASharedExplicitSeed() {
        for (Case scenario : cases()) {
            RoomSeedPolicy shared = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
            RoomSimulationSession first = session(definition("ROOM-A", scenario), shared);
            RoomSimulationSession second = session(definition("ROOM-B", scenario), shared);
            for (int i = 0; i < 3; i++) {
                first.step();
                second.step();
            }
            // Equivalent rooms differing only in code, driven by the same seed, run identically.
            assertEquals(outcome(first), outcome(second), scenario.label());
        }
    }

    @Test
    void shouldDriveTheDistributedScenarioRooms() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        Map<RoomCode, Datacenter> models = new DatacenterSiteFactory().create(site);
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        List<RoomSimulationSession> sessions = new ArrayList<>();
        for (RoomScopedDatacenterDefinition room : site.rooms()) {
            Datacenter datacenter = models.get(room.roomCode());
            RoomInputSources inputs = sources.create(room, datacenter, policy);
            sessions.add(new RoomSimulationSession(room, datacenter, STEP,
                    inputs.workloadSource(), inputs.serverPowerInputSource()));
        }
        assertEquals(2, sessions.size());

        // The reference rooms differ in layout, so a shared outcome would prove nothing about the seed;
        // what this checks is that both run and stay independent.
        sessions.getFirst().step();
        assertEquals(1L, sessions.getFirst().currentTick().index());
        assertEquals(0L, sessions.get(1).currentTick().index());
        assertTrue(sessions.getFirst().datacenter().getTotalItPowerWatts() > 0.0f);

        sessions.get(1).step();
        assertEquals(1L, sessions.get(1).currentTick().index());
        assertEquals(1L, sessions.getFirst().currentTick().index());
    }
}

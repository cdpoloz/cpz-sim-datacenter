package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class RoomSimulationSessionTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Duration STEP = Duration.ofSeconds(30);

    /** Deterministic workload that also counts how many samples were asked for. */
    private static final class CountingWorkloadSource implements WorkloadSource {
        private final AtomicInteger reads = new AtomicInteger();
        private final double value;

        CountingWorkloadSource(double value) {
            this.value = value;
        }

        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            reads.incrementAndGet();
            return value;
        }

        int reads() {
            return reads.get();
        }
    }

    /** Workload that fails once the simulation has started, to observe a failing stage. */
    private static final class FailingWorkloadSource implements WorkloadSource {
        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            reads.incrementAndGet();
            throw new IllegalStateException("workload feed lost");
        }

        int reads() {
            return reads.get();
        }
    }

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static RoomScopedDatacenterDefinition roomOf(DatacenterSiteDefinition site, RoomCode code) {
        return site.findRoom(code).orElseThrow();
    }

    private static DatacenterDefinition compositionDefinition() {
        return new JsonDatacenterConfigLoader().load(COMPOSITION);
    }

    private static RoomScopedDatacenterDefinition compositionRoom() {
        return new RoomScopedDatacenterDefinition(compositionDefinition());
    }

    // 1. Construction over the official scenario

    @Test
    void shouldBuildASessionWithoutAdvancingOrReadingWorkload() {
        DatacenterSiteDefinition site = scenario();
        Map<RoomCode, Datacenter> models = new DatacenterSiteFactory().create(site);
        Datacenter model = models.get(ROOM_01);
        CountingWorkloadSource workload = new CountingWorkloadSource(0.5);

        RoomSimulationSession session =
                new RoomSimulationSession(roomOf(site, ROOM_01), model, STEP, workload, null);

        assertEquals(ROOM_01, session.roomCode());
        assertSame(model, session.datacenter(), "the session must adopt the supplied model");
        assertSame(session.composition(), session.composition(), "the composition must be stable");

        SimulationTick initial = session.currentTick();
        assertEquals(0L, initial.index());
        assertEquals(Duration.ZERO, initial.elapsedTime());
        assertEquals(STEP, initial.deltaTime());
        assertEquals(0, workload.reads(), "construction must read no workload sample");

        // Querying does not advance.
        assertEquals(0L, session.currentTick().index());
        assertEquals(0L, session.currentTick().index());
        assertEquals(0, workload.reads());
    }

    // 2. Advancing

    @Test
    void shouldAdvanceWithTheRequestedStepAndMutateTheAdoptedModel() {
        DatacenterSiteDefinition site = scenario();
        Datacenter model = new DatacenterSiteFactory().create(site).get(ROOM_02);
        RoomSimulationSession session = new RoomSimulationSession(
                roomOf(site, ROOM_02), model, STEP, new CountingWorkloadSource(1.0), null);

        Server server = model.getServers().stream()
                .filter(candidate -> candidate.getStatus() != com.cpz.sim.datacenter.model.HardwareStatus.OFFLINE)
                .findFirst().orElseThrow();
        float powerBefore = server.getCurrentPowerWatts();

        SimulationTick first = session.step();
        assertEquals(1L, first.index());
        assertEquals(STEP, first.elapsedTime());
        assertEquals(STEP, first.deltaTime());
        assertEquals(1L, session.currentTick().index());

        assertTrue(server.getCurrentPowerWatts() > powerBefore,
                "a full-utilization step must raise the power of an online server");

        SimulationTick third = null;
        for (int i = 0; i < 2; i++) third = session.step();
        assertEquals(3L, third.index());
        assertEquals(STEP.multipliedBy(3), third.elapsedTime());
        assertEquals(STEP, third.deltaTime());
    }

    @Test
    void shouldRegisterTheCompositionExactlyOnce() {
        // Reference path: the composition registered directly, with its own engine and model.
        DatacenterDefinition definition = compositionDefinition();
        Datacenter referenceModel = new DatacenterFactory().create(definition);
        CountingWorkloadSource referenceWorkload = new CountingWorkloadSource(0.4);
        SimulationEngine referenceEngine = new SimulationEngine(new SimulationClock(STEP));
        new DatacenterSimulationCompositionFactory()
                .register(referenceEngine, definition, referenceModel, referenceWorkload, null);
        referenceEngine.step();

        // Session path, same inputs.
        Datacenter sessionModel = new DatacenterFactory().create(definition);
        CountingWorkloadSource sessionWorkload = new CountingWorkloadSource(0.4);
        RoomSimulationSession session =
                new RoomSimulationSession(compositionRoom(), sessionModel, STEP, sessionWorkload, null);
        session.step();

        assertTrue(referenceWorkload.reads() > 0, "the reference path must read the workload");
        assertEquals(referenceWorkload.reads(), sessionWorkload.reads(),
                "a doubly registered composition would read every sample twice");
    }

    // 3. Equivalence with the traditional composition

    @Test
    void shouldMatchTheTraditionalCompositionStepByStep() {
        DatacenterDefinition definition = compositionDefinition();

        Datacenter referenceModel = new DatacenterFactory().create(definition);
        SimulationEngine referenceEngine = new SimulationEngine(new SimulationClock(STEP));
        DatacenterSimulationComposition reference = new DatacenterSimulationCompositionFactory()
                .register(referenceEngine, definition, referenceModel, new CountingWorkloadSource(0.65), null);

        Datacenter sessionModel = new DatacenterFactory().create(definition);
        RoomSimulationSession session = new RoomSimulationSession(
                compositionRoom(), sessionModel, STEP, new CountingWorkloadSource(0.65), null);

        for (int i = 0; i < 3; i++) {
            SimulationTick referenceTick = referenceEngine.step();
            SimulationTick sessionTick = session.step();
            assertEquals(referenceTick, sessionTick);

            assertEquals(referenceModel.getTotalItPowerWatts(), sessionModel.getTotalItPowerWatts(),
                    "IT power must match at tick " + referenceTick.index());
            assertEquals(reference.energySystem().getConsumedEnergyWh(),
                    session.composition().energySystem().getConsumedEnergyWh(),
                    "accumulated energy must match at tick " + referenceTick.index());

            for (Server expected : referenceModel.getServers()) {
                Server actual = sessionModel.getServer(expected.getLocation()).orElseThrow();
                assertNotSame(expected, actual);
                assertEquals(expected.getUtilization(), actual.getUtilization());
                assertEquals(expected.getCurrentPowerWatts(), actual.getCurrentPowerWatts());
                assertEquals(expected.getStatus(), actual.getStatus());
                assertEquals(
                        reference.temperatureSystem().getThermalStateAt(expected.getLocation())
                                .getTemperatureCelsius(),
                        session.composition().temperatureSystem().getThermalStateAt(actual.getLocation())
                                .getTemperatureCelsius());
            }

            assertEquals(reference.coolingSnapshot().isPresent(), session.composition().coolingSnapshot().isPresent());
            if (reference.coolingSnapshot().isPresent())
                assertEquals(reference.coolingSnapshot().orElseThrow().totalElectricalPowerWatts(),
                        session.composition().coolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        }
    }

    // 4. Two independent sessions

    @Test
    void shouldAdvanceOneSessionWithoutTouchingTheOther() {
        DatacenterSiteDefinition site = scenario();
        Map<RoomCode, Datacenter> models = new DatacenterSiteFactory().create(site);

        CountingWorkloadSource firstWorkload = new CountingWorkloadSource(1.0);
        CountingWorkloadSource secondWorkload = new CountingWorkloadSource(1.0);
        RoomSimulationSession first = new RoomSimulationSession(
                roomOf(site, ROOM_01), models.get(ROOM_01), STEP, firstWorkload, null);
        RoomSimulationSession second = new RoomSimulationSession(
                roomOf(site, ROOM_02), models.get(ROOM_02), STEP, secondWorkload, null);

        assertNotSame(first.composition(), second.composition());
        assertNotSame(first.composition().energySystem(), second.composition().energySystem());
        assertNotSame(first.composition().temperatureSystem(), second.composition().temperatureSystem());
        assertNotSame(first.composition().coolingSystem(), second.composition().coolingSystem());

        float secondPowerBefore = models.get(ROOM_02).getTotalItPowerWatts();
        double secondEnergyBefore = second.composition().energySystem().getConsumedEnergyWh();

        first.step();

        assertEquals(1L, first.currentTick().index());
        assertEquals(0L, second.currentTick().index(), "the other room must stay at tick 0");
        assertEquals(0, secondWorkload.reads(), "the other room must not consume its source");
        assertEquals(secondPowerBefore, models.get(ROOM_02).getTotalItPowerWatts());
        assertEquals(secondEnergyBefore, second.composition().energySystem().getConsumedEnergyWh());
        assertTrue(firstWorkload.reads() > 0);

        int firstReadsAfterOwnStep = firstWorkload.reads();
        float firstPowerAfterOwnStep = models.get(ROOM_01).getTotalItPowerWatts();
        double firstEnergyAfterOwnStep = first.composition().energySystem().getConsumedEnergyWh();

        second.step();

        assertEquals(1L, second.currentTick().index());
        assertEquals(1L, first.currentTick().index(), "the first room must not advance again");
        assertEquals(firstReadsAfterOwnStep, firstWorkload.reads());
        assertEquals(firstPowerAfterOwnStep, models.get(ROOM_01).getTotalItPowerWatts());
        assertEquals(firstEnergyAfterOwnStep, first.composition().energySystem().getConsumedEnergyWh());
        assertTrue(secondWorkload.reads() > 0);
    }

    // 5. Rejections and failure

    @Test
    void shouldRejectNullRoom() {
        Datacenter model = new DatacenterFactory().create(compositionDefinition());
        assertThrows(NullPointerException.class,
                () -> new RoomSimulationSession(null, model, STEP, new CountingWorkloadSource(0.5), null));
    }

    @Test
    void shouldRejectNullDatacenter() {
        assertThrows(NullPointerException.class, () -> new RoomSimulationSession(
                compositionRoom(), null, STEP, new CountingWorkloadSource(0.5), null));
    }

    @Test
    void shouldRejectNullTimeStep() {
        Datacenter model = new DatacenterFactory().create(compositionDefinition());
        assertThrows(NullPointerException.class, () -> new RoomSimulationSession(
                compositionRoom(), model, null, new CountingWorkloadSource(0.5), null));
    }

    @Test
    void shouldRejectNonPositiveTimeStep() {
        Datacenter model = new DatacenterFactory().create(compositionDefinition());
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1)))
            assertThrows(IllegalArgumentException.class, () -> new RoomSimulationSession(
                    compositionRoom(), model, invalid, new CountingWorkloadSource(0.5), null));
    }

    @Test
    void shouldRejectAMissingRequiredSourceAndAcceptTheOptionalOneAsNull() {
        Datacenter model = new DatacenterFactory().create(compositionDefinition());
        // UTILIZATION_DRIVEN requires the workload source and admits a null power source.
        assertThrows(NullPointerException.class,
                () -> new RoomSimulationSession(compositionRoom(), model, STEP, null, null));
        Datacenter other = new DatacenterFactory().create(compositionDefinition());
        assertEquals(0L, new RoomSimulationSession(compositionRoom(), other, STEP,
                new CountingWorkloadSource(0.5), null).currentTick().index());
    }

    @Test
    void shouldRejectADefinitionWithoutCooling() {
        DatacenterDefinition base = compositionDefinition();
        DatacenterDefinition withoutCooling = new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(base.layout().room(), base.layout().hotAisles(),
                        base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), null,
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                null, null, base.alertPolicy());
        Datacenter model = new DatacenterFactory().create(withoutCooling);
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(withoutCooling);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new RoomSimulationSession(room, model, STEP, new CountingWorkloadSource(0.5), null));
        assertTrue(failure.getMessage().contains("cooling"), failure.getMessage());
    }

    @Test
    void shouldPropagateAFailingSourceWithoutRetryingTheTick() {
        DatacenterDefinition definition = compositionDefinition();
        Datacenter model = new DatacenterFactory().create(definition);
        FailingWorkloadSource failing = new FailingWorkloadSource();
        RoomSimulationSession session =
                new RoomSimulationSession(compositionRoom(), model, STEP, failing, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, session::step);
        assertEquals("workload feed lost", failure.getMessage());
        assertEquals(1, failing.reads(), "the tick must not be retried");

        // Foundation advances the clock before running the systems, so the index alone proves nothing.
        assertEquals(1L, session.currentTick().index());
        assertEquals(STEP, session.currentTick().elapsedTime());
    }

    @Test
    void shouldNotShareSourcesBetweenSessionsOfTheSameRoomDefinition() {
        DatacenterDefinition definition = compositionDefinition();
        List<CountingWorkloadSource> sources = new ArrayList<>();
        List<RoomSimulationSession> sessions = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            CountingWorkloadSource workload = new CountingWorkloadSource(0.3);
            sources.add(workload);
            sessions.add(new RoomSimulationSession(new RoomScopedDatacenterDefinition(definition),
                    new DatacenterFactory().create(definition), STEP, workload, null));
        }
        sessions.getFirst().step();
        assertTrue(sources.getFirst().reads() > 0);
        assertEquals(0, sources.get(1).reads());
        assertEquals(0L, sessions.get(1).currentTick().index());

        ServerLocation any = sessions.getFirst().datacenter().getServers().getFirst().getLocation();
        assertNotSame(sessions.getFirst().datacenter().getServer(any).orElseThrow(),
                sessions.get(1).datacenter().getServer(any).orElseThrow());
    }
}

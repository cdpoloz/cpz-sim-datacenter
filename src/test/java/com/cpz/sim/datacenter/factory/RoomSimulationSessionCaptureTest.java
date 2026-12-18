package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerGroupOperationalSnapshot;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The local contract of {@link RoomSimulationSession#captureCurrentStep()}.
 *
 * <p>What a capture refuses to answer is as much part of the contract as what it returns: the origin, an
 * advance in progress and an advance that failed all have no current step, and none of them may be
 * presented as one. The rest of the class checks that capturing stays a read: it does not advance, does
 * not consume inputs, does not cache, and hands out snapshots that stay valid afterwards.
 *
 * @author CPZ
 */
class RoomSimulationSessionCaptureTest {

    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");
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
        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            throw new IllegalStateException("workload feed lost");
        }
    }

    /**
     * Workload that tries to capture the room it feeds, from inside the advance that reads it.
     *
     * <p>This is where an input observer runs, so it is the one place a consumer can reach a room whose
     * tick is only half applied.
     */
    private static final class CapturingWorkloadSource implements WorkloadSource {
        private final List<RuntimeException> rejections = new ArrayList<>();
        private RoomSimulationSession session;

        void observe(RoomSimulationSession session) {
            this.session = session;
        }

        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            if (session != null) {
                try {
                    session.captureCurrentStep();
                    rejections.add(null);
                } catch (RuntimeException rejection) {
                    rejections.add(rejection);
                }
            }
            return 0.5;
        }

        List<RuntimeException> rejections() {
            return List.copyOf(rejections);
        }
    }

    /**
     * Workload that advances the room it feeds, from inside the advance that reads it.
     *
     * <p>The nested call is attempted <b>once</b>, and the attempt is marked before it is made, so a
     * room that admitted the nested advance would not recurse without end while this test observes it.
     * What happens to the rejection is the caller's choice: {@code propagate} decides whether the
     * source rethrows it or swallows it and feeds a valid sample.</p>
     */
    private static final class NestedStepWorkloadSource implements WorkloadSource {
        private final boolean propagate;
        private RoomSimulationSession session;
        private boolean attempted;
        private boolean nestedCompleted;
        private IllegalStateException rejection;
        private SimulationTick clockSeenAfterRejection;
        private RuntimeException captureRejection;

        NestedStepWorkloadSource(boolean propagate) {
            this.propagate = propagate;
        }

        void observe(RoomSimulationSession session) {
            this.session = session;
        }

        @Override
        public double getUtilization(Server server, SimulationTick tick) {
            if (session != null && !attempted) {
                attempted = true;
                try {
                    session.step();
                    nestedCompleted = true;
                } catch (IllegalStateException refused) {
                    rejection = refused;
                    clockSeenAfterRejection = session.currentTick();
                    try {
                        session.captureCurrentStep();
                    } catch (RuntimeException refusedCapture) {
                        captureRejection = refusedCapture;
                    }
                    if (propagate) throw refused;
                }
            }
            return 0.5;
        }

        boolean attempted() {
            return attempted;
        }

        boolean nestedCompleted() {
            return nestedCompleted;
        }

        IllegalStateException rejection() {
            return rejection;
        }

        SimulationTick clockSeenAfterRejection() {
            return clockSeenAfterRejection;
        }

        RuntimeException captureRejection() {
            return captureRejection;
        }
    }

    private static DatacenterDefinition compositionDefinition() {
        return new JsonDatacenterConfigLoader().load(COMPOSITION);
    }

    private static RoomSimulationSession session(DatacenterDefinition definition, Duration step,
            WorkloadSource workload) {
        return new RoomSimulationSession(new RoomScopedDatacenterDefinition(definition),
                new DatacenterFactory().create(definition), step, workload, null);
    }

    private static RoomSimulationSession session(WorkloadSource workload) {
        return session(compositionDefinition(), STEP, workload);
    }

    // ---------------------------------------------------------------- nothing to capture

    @Test
    void shouldRefuseToCaptureAtTheOrigin() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.5));

        IllegalStateException rejection =
                assertThrows(IllegalStateException.class, session::captureCurrentStep);

        assertEquals("room 'ROOM-01' has completed no step yet and has no current step to capture",
                rejection.getMessage());
        assertEquals(0L, session.currentTick().index(), "a refused capture must not advance anything");
    }

    @Test
    void shouldRefuseToCaptureFromInsideAnAdvance() {
        CapturingWorkloadSource workload = new CapturingWorkloadSource();
        RoomSimulationSession session = session(workload);
        workload.observe(session);

        session.step();

        List<RuntimeException> rejections = workload.rejections();
        assertFalse(rejections.isEmpty(), "the advance must have read the workload at least once");
        for (RuntimeException rejection : rejections) {
            assertNotNull(rejection, "a capture from inside an advance must be refused");
            assertEquals(IllegalStateException.class, rejection.getClass());
            assertEquals("room 'ROOM-01' cannot be captured while it is advancing: the tick in progress"
                    + " has not completed", rejection.getMessage());
        }
        // The advance itself completed, so the finished step is capturable from outside it.
        assertEquals(1L, session.captureCurrentStep().tickIndex());
    }

    @Test
    void shouldRefuseToCaptureAfterAFailedAdvance() {
        RoomSimulationSession session = session(new FailingWorkloadSource());

        assertEquals("workload feed lost",
                assertThrows(IllegalStateException.class, session::step).getMessage());

        // Foundation moved the clock before the systems ran, so the index alone proves nothing.
        assertEquals(1L, session.currentTick().index());
        assertEquals("room 'ROOM-01' failed to advance and cannot be captured: its model may hold a"
                + " partially applied tick",
                assertThrows(IllegalStateException.class, session::captureCurrentStep).getMessage());
    }

    @Test
    void shouldStayUncapturableAfterAFailureEvenIfALaterAdvanceSucceeds() {
        AtomicInteger reads = new AtomicInteger();
        WorkloadSource failingOnce = (server, tick) -> {
            if (reads.incrementAndGet() == 1) throw new IllegalStateException("workload feed lost");
            return 0.5;
        };
        RoomSimulationSession session = session(failingOnce);

        assertThrows(IllegalStateException.class, session::step);
        session.step();

        // A later advance is not a recovery: this session never repairs the tick left half applied.
        assertEquals("room 'ROOM-01' failed to advance and cannot be captured: its model may hold a"
                + " partially applied tick",
                assertThrows(IllegalStateException.class, session::captureCurrentStep).getMessage());
    }

    @Test
    void shouldReportAFailedFirstAdvanceRatherThanTheOrigin() {
        RoomSimulationSession session = session(new FailingWorkloadSource());

        assertThrows(IllegalStateException.class, session::step);

        assertTrue(assertThrows(IllegalStateException.class, session::captureCurrentStep)
                .getMessage().contains("failed to advance"));
    }

    @Test
    void shouldRejectANestedAdvanceAndStillFinishTheOuterOne() {
        NestedStepWorkloadSource workload = new NestedStepWorkloadSource(false);
        RoomSimulationSession session = session(workload);
        workload.observe(session);

        SimulationTick produced = session.step();

        assertTrue(workload.attempted(), "the advance must have reached the nested attempt");
        assertFalse(workload.nestedCompleted(), "a nested advance must be refused, not executed");
        assertEquals("room 'ROOM-01' is already advancing and cannot be advanced again from inside"
                + " that advance", workload.rejection().getMessage());
        // The refused attempt left the clock exactly where the outer advance had put it.
        assertEquals(1L, workload.clockSeenAfterRejection().index());
        assertEquals(STEP, workload.clockSeenAfterRejection().elapsedTime());
        // And the room was still mid-tick, so capturing it was refused for that reason.
        assertEquals("room 'ROOM-01' cannot be captured while it is advancing: the tick in progress"
                + " has not completed", workload.captureRejection().getMessage());

        // The outer advance completed once, and agrees with the clock and with the capture.
        assertEquals(1L, produced.index());
        assertEquals(1L, session.currentTick().index());
        assertEquals(STEP, session.currentTick().elapsedTime());
        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();
        assertEquals(produced.index(), step.tickIndex());
        assertEquals(produced.elapsedSeconds(), step.elapsedSeconds());

        // A later, ordinary advance is unaffected: the restriction is reentrancy, nothing else.
        assertEquals(2L, session.step().index());
        assertEquals(2L, session.captureCurrentStep().tickIndex());
    }

    @Test
    void shouldPropagateANestedRejectionAndLeaveTheRoomUncapturable() {
        NestedStepWorkloadSource workload = new NestedStepWorkloadSource(true);
        RoomSimulationSession session = session(workload);
        session.step();
        DatacenterSimulationStepSnapshot retained = session.captureCurrentStep();
        String whenCaptured = StepSnapshotDump.of(retained);
        workload.observe(session);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, session::step);

        assertFalse(workload.nestedCompleted(), "a nested advance must be refused, not executed");
        assertSame(workload.rejection(), thrown, "the rejection must travel out unwrapped");
        // Exactly one advance was started, by the outer call that then failed.
        assertEquals(2L, session.currentTick().index());
        assertEquals(STEP.multipliedBy(2), session.currentTick().elapsedTime());
        // A completed tick 1 exists, and it is still not capturable: the failed advance wins.
        assertEquals("room 'ROOM-01' failed to advance and cannot be captured: its model may hold a"
                + " partially applied tick",
                assertThrows(IllegalStateException.class, session::captureCurrentStep).getMessage());
        assertEquals(whenCaptured, StepSnapshotDump.of(retained), "a retained step must not change");
    }

    // ---------------------------------------------------------------- what a capture answers

    @Test
    void shouldCaptureTheCompletedStepWithItsOwnTimeAndComponents() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.5));
        SimulationTick produced = session.step();

        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

        assertEquals(produced.index(), step.tickIndex());
        assertEquals(produced.elapsedSeconds(), step.elapsedSeconds());
        assertEquals(produced.index(), step.energySnapshot().tickIndex());
        assertEquals(produced.index(), step.temperatureSnapshot().tickIndex());
        assertEquals(produced.index(), step.healthSnapshot().tickIndex());
        assertEquals(produced.elapsedSeconds(), step.operationalSnapshot().elapsedSeconds());
        assertEquals(session.composition().coolingSnapshot(), step.coolingSnapshot());
        assertEquals(session.composition().coupledThermalSnapshot(), step.coupledThermalSnapshot());
        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.hasRackCoolingSnapshot());
        assertTrue(step.facilityEnergySnapshot().isPresent());
        assertTrue(step.operationalSnapshot().roomAirSnapshot().isPresent());
    }

    @Test
    void shouldKeepFractionalSecondsOfTheConfiguredStep() {
        Duration fractional = Duration.ofMillis(1500);
        RoomSimulationSession session =
                session(compositionDefinition(), fractional, new CountingWorkloadSource(0.5));

        SimulationTick first = session.step();
        DatacenterSimulationStepSnapshot afterFirst = session.captureCurrentStep();
        session.step();
        DatacenterSimulationStepSnapshot afterSecond = session.captureCurrentStep();

        assertEquals(1.5, first.elapsedSeconds());
        assertEquals(1.5, afterFirst.elapsedSeconds());
        assertEquals(3.0, afterSecond.elapsedSeconds());
        assertEquals(3.0, afterSecond.energySnapshot().elapsedSeconds());
        assertEquals(3.0, afterSecond.operationalSnapshot().elapsedSeconds());
        assertEquals(fractional, session.currentTick().deltaTime());
    }

    @Test
    void shouldCaptureEveryCompletedStepAsTheCurrentOne() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.5));
        List<DatacenterSimulationStepSnapshot> captured = new ArrayList<>();

        for (int tick = 1; tick <= 4; tick++) {
            SimulationTick produced = session.step();
            DatacenterSimulationStepSnapshot step = session.captureCurrentStep();
            assertEquals(produced.index(), step.tickIndex());
            assertEquals(produced.elapsedSeconds(), step.elapsedSeconds());
            captured.add(step);
        }

        assertEquals(List.of(1L, 2L, 3L, 4L),
                captured.stream().map(DatacenterSimulationStepSnapshot::tickIndex).toList());
    }

    @Test
    void shouldLeaveAbsentCapturesAbsentInsteadOfZero() {
        DatacenterDefinition uncoupled = withoutCoupledRoom(compositionDefinition());
        RoomSimulationSession session = session(uncoupled, STEP, new CountingWorkloadSource(0.5));
        session.step();

        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

        assertEquals(Optional.empty(), step.coupledThermalSnapshot());
        assertEquals(Optional.empty(), step.rackCoolingSnapshot());
        assertEquals(Optional.empty(), step.facilityEnergySnapshot());
        assertEquals(Optional.empty(), step.operationalSnapshot().roomAirSnapshot());
        assertFalse(step.hasRackCoolingSnapshot());
        // The legacy route still publishes room cooling, which is the one capture that does exist.
        assertTrue(step.hasCoolingSnapshot());
    }

    // ---------------------------------------------------------------- capturing is a read

    @Test
    void shouldNotAdvanceConsumeInputsOrTouchTheModelWhileCapturing() {
        CountingWorkloadSource workload = new CountingWorkloadSource(0.5);
        RoomSimulationSession session = session(workload);
        session.step();

        SimulationTick clockBefore = session.currentTick();
        int readsBefore = workload.reads();
        double energyBefore = session.composition().energySystem().getConsumedEnergyWh();
        float powerBefore = session.datacenter().getTotalItPowerWatts();
        String modelBefore = modelStateOf(session);

        for (int capture = 0; capture < 3; capture++) session.captureCurrentStep();

        assertEquals(clockBefore, session.currentTick());
        assertEquals(readsBefore, workload.reads(), "a capture must read no input sample");
        assertEquals(energyBefore, session.composition().energySystem().getConsumedEnergyWh());
        assertEquals(powerBefore, session.datacenter().getTotalItPowerWatts());
        assertEquals(modelBefore, modelStateOf(session));
    }

    @Test
    void shouldProduceEquivalentValuesWhenRepeatedOverTheSameState() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.5));
        session.step();

        DatacenterSimulationStepSnapshot first = session.captureCurrentStep();
        DatacenterSimulationStepSnapshot second = session.captureCurrentStep();

        assertNotSame(first, second, "a capture must not be cached and handed out again");
        assertEquals(StepSnapshotDump.of(first), StepSnapshotDump.of(second));
    }

    @Test
    void shouldFollowTheStateInsteadOfCachingTheFirstCapture() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.9));
        session.step();
        DatacenterSimulationStepSnapshot first = session.captureCurrentStep();
        String firstDump = StepSnapshotDump.of(first);

        session.step();
        DatacenterSimulationStepSnapshot second = session.captureCurrentStep();

        assertEquals(2L, second.tickIndex());
        assertNotEquals(firstDump, StepSnapshotDump.of(second));
        assertEquals(firstDump, StepSnapshotDump.of(first), "a retained step must not change");
    }

    @Test
    void shouldKeepRetainedStepsStableWhileTheRoomKeepsAdvancing() {
        RoomSimulationSession session = session(new CountingWorkloadSource(0.7));
        session.step();
        DatacenterSimulationStepSnapshot retained = session.captureCurrentStep();
        String whenCaptured = StepSnapshotDump.of(retained);

        for (int tick = 0; tick < 5; tick++) session.step();

        assertEquals(whenCaptured, StepSnapshotDump.of(retained));
        assertEquals(6L, session.captureCurrentStep().tickIndex());
        assertEquals(whenCaptured, StepSnapshotDump.of(retained));
    }

    // ---------------------------------------------------------------- hot-aisle groups

    @Test
    void shouldExposeOneGroupPerDeclaredHotAisleWithItsInstalledServers() {
        DatacenterDefinition definition = compositionDefinition();
        RoomSimulationSession session = session(definition, STEP, new CountingWorkloadSource(0.5));
        session.step();

        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

        List<String> declared =
                definition.layout().hotAisles().stream().map(HotAisleDefinition::code).toList();
        assertEquals(Set.copyOf(declared), step.operationalSnapshot().serverGroups().keySet());
        for (HotAisleDefinition aisle : definition.layout().hotAisles()) {
            Set<ServerLocation> expected = session.datacenter().getServers().stream()
                    .map(Server::getLocation)
                    .filter(location -> aisle.columns().contains(location.column()))
                    .collect(Collectors.toUnmodifiableSet());
            ServerGroupOperationalSnapshot group =
                    step.operationalSnapshot().serverGroups().get(aisle.code());
            assertEquals(aisle.code(), group.groupCode());
            assertEquals(expected.size(), group.installedServerCount());
            assertTrue(expected.contains(group.maximumTemperatureLocation().orElseThrow()));
        }
    }

    @Test
    void shouldCaptureARoomThatDeclaresNoHotAisle() {
        DatacenterDefinition definition = withHotAisles(compositionDefinition(), null);
        RoomSimulationSession session = session(definition, STEP, new CountingWorkloadSource(0.5));
        session.step();

        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

        assertEquals(Set.of(), step.operationalSnapshot().serverGroups().keySet());
        assertFalse(step.operationalSnapshot().racks().isEmpty(), "the rest of the capture is unaffected");
    }

    @Test
    void shouldAdmitAHotAisleWhoseColumnsHoldNoInstalledServer() {
        // A rack in a column of its own, with no server and outside every cooling zone, is a
        // configuration the validator admits: zones must hold servers, racks need not be zoned.
        DatacenterDefinition definition = withEmptyColumnAisle(compositionDefinition());
        RoomSimulationSession session = session(definition, STEP, new CountingWorkloadSource(0.5));
        session.step();

        DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

        assertEquals(Set.of("HA01", "HA02", "HA-EMPTY"), step.operationalSnapshot().serverGroups().keySet());
        ServerGroupOperationalSnapshot empty = step.operationalSnapshot().serverGroups().get("HA-EMPTY");
        assertEquals(0, empty.installedServerCount());
        assertEquals(0, empty.onlineServerCount());
        assertTrue(Double.isNaN(empty.averageOnlineTemperatureCelsius()));
        assertTrue(Double.isNaN(empty.averageOnlineUtilization()));
        assertTrue(Double.isNaN(empty.maximumTemperatureCelsius()));
        assertEquals(Optional.empty(), empty.maximumTemperatureLocation());
        assertEquals(4, step.operationalSnapshot().serverGroups().get("HA01").installedServerCount());
        assertEquals(4, step.operationalSnapshot().serverGroups().get("HA02").installedServerCount());
    }

    // ---------------------------------------------------------------- helpers

    private static String modelStateOf(RoomSimulationSession session) {
        return session.datacenter().getServers().stream()
                .map(server -> server.getLocation().code() + "="
                        + session.composition().temperatureSystem()
                                .getThermalStateAt(server.getLocation()).getTemperatureCelsius()
                        + "|" + server.getCurrentPowerWatts() + "|" + server.getStatus()
                        + "|" + server.getUtilization())
                .sorted()
                .collect(Collectors.joining(";"));
    }

    private static DatacenterDefinition withHotAisles(DatacenterDefinition base,
            List<HotAisleDefinition> aisles) {
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(base.layout().room(), aisles, base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
    }

    /** Adds an unzoned, serverless rack in a column of its own and an aisle that covers only it. */
    private static DatacenterDefinition withEmptyColumnAisle(DatacenterDefinition base) {
        List<RackDefinition> racks = new ArrayList<>(base.layout().racks());
        racks.add(new RackDefinition("R05", "C03", "ROW-R05", List.of("S01", "S02")));
        List<HotAisleDefinition> aisles = new ArrayList<>(base.layout().hotAisles());
        aisles.add(new HotAisleDefinition("HA-EMPTY", List.of("C03")));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(base.layout().room(), List.copyOf(aisles), List.copyOf(racks)),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
    }

    /** Drops the room-air model and the dedicated rack unit, which is the legacy thermal route. */
    static DatacenterDefinition withoutCoupledRoom(DatacenterDefinition base) {
        return new DatacenterDefinition(base.name(), base.layout(), base.serverModels(), base.servers(),
                base.temperature(), base.health(), base.cooling(), base.dataInputMode(),
                base.powerInputGranularity(), base.temperatureInputGranularity(), null, null,
                base.alertPolicy());
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failing attempt does to the publication of a site, and what it must leave exactly as it was.
 *
 * <p>The matrix covers the four places an attempt can fail after it has started — running a room,
 * capturing one, assembling the candidate, rebuilding the site — plus the calls that are rejected
 * rather than attempted. For every one of them the same two questions are asked: is the diagnosis the
 * truth about where the attempt was, and is the previously published pair still there, instance for
 * instance. Nothing here is rolled back, retried or compensated, and nothing partial is ever visible.
 *
 * <p>Failures of a room's execution are induced through {@link WorkloadReadObserver}, inside a real
 * read. The three stages that read no source are induced through {@link SitePublicationObserver},
 * immediately before the real operation; the diagnosis of an induced failure and of one raised inside
 * the operation is the same, and where that distinction matters it is stated at the test.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorPublicationFailureTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_Z = new RoomCode("ROOM-Z");
    private static final RoomCode ROOM_M = new RoomCode("ROOM-M");
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");

    // Probes: they observe immutable values and, at most, throw a prepared instance.

    /** Records which room executed which tick, and can fail one room at one tick. */
    private static final class ReadProbe implements WorkloadReadObserver {

        private final Map<String, Integer> reads = new LinkedHashMap<>();
        private final RoomCode failingRoom;
        private final long failingTick;
        private final RuntimeException failure;

        ReadProbe() {
            this(null, 0L, null);
        }

        ReadProbe(RoomCode failingRoom, long failingTick, RuntimeException failure) {
            this.failingRoom = failingRoom;
            this.failingTick = failingTick;
            this.failure = failure;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(room.value() + "@" + tick.index(), 1, Integer::sum);
            if (room.equals(failingRoom) && tick.index() == failingTick) throw failure;
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }

    /**
     * Records the publication stages a site goes through, and can fail exactly one of them.
     *
     * <p>Its record is what proves which rooms were asked for a capture and which were never reached:
     * the sequence stops where the attempt stopped, and no later room appears in it.
     *
     * <p>A prepared failure fires <b>once</b>. A site that is rebuilt runs the same ticks again, and a
     * fault that repeated itself there would be testing recovery from a permanent defect instead of
     * the conservation this class is about.
     */
    private static final class PublicationProbe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();
        private final RoomCode failingCapture;
        private final long failingTick;
        private final boolean failAssembly;
        private final SiteRestartFailurePhase failingRestartStage;
        private final RuntimeException failure;
        private boolean fired;

        private PublicationProbe(RoomCode failingCapture, long failingTick, boolean failAssembly,
                SiteRestartFailurePhase failingRestartStage, RuntimeException failure) {
            this.failingCapture = failingCapture;
            this.failingTick = failingTick;
            this.failAssembly = failAssembly;
            this.failingRestartStage = failingRestartStage;
            this.failure = failure;
        }

        static PublicationProbe watching() {
            return new PublicationProbe(null, 0L, false, null, null);
        }

        static PublicationProbe failingCapture(RoomCode room, long tick, RuntimeException failure) {
            return new PublicationProbe(room, tick, false, null, failure);
        }

        static PublicationProbe failingAssembly(long tick, RuntimeException failure) {
            return new PublicationProbe(null, tick, true, null, failure);
        }

        static PublicationProbe failingRestart(SiteRestartFailurePhase stage, RuntimeException failure) {
            return new PublicationProbe(null, 0L, false, stage, failure);
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
            if (room.equals(failingCapture) && tick.index() == failingTick) fail();
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
            if (failAssembly && tick.index() == failingTick) fail();
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            stages.add("restart:" + stage);
            if (stage == failingRestartStage) fail();
        }

        /** Throws the prepared failure the first time a match is reached, and only then. */
        private void fail() {
            if (fired) return;
            fired = true;
            throw failure;
        }

        List<String> stages() {
            return List.copyOf(stages);
        }
    }

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    private static DatacenterDefinition utilization(String roomCode) {
        DatacenterDefinition base = base();
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), 1.0f));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    /** Three rooms declared out of alphabetical order, which is the order every traversal must follow. */
    private static DatacenterSiteDefinition threeRooms() {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : List.of("ROOM-Z", "ROOM-M", "ROOM-A"))
            rooms.add(new RoomScopedDatacenterDefinition(utilization(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        builder.append(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                builder.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        builder.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        builder.append("servers=").append(snapshot.operational().servers()).append('\n');
        builder.append("cooling=").append(snapshot.operational().cooling()).append('\n');
        return builder.toString();
    }

    private static DatacenterSiteCoordinationException failingStep(DatacenterSiteCoordinator coordinator) {
        return assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
    }

    // 1. A room that fails while it runs

    @Test
    void shouldKeepTheOriginAndPublishNothingWhenARoomFailsOnTheFirstAttempt() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-M");
        ReadProbe reads = new ReadProbe(ROOM_M, 1L, cause);
        PublicationProbe stages = PublicationProbe.watching();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reads, stages);

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertSame(cause, thrown.getCause(), "the very exception the room threw, wrapped once");
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, failure.phase());
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(List.of(ROOM_Z), failure.completedRooms(), "declaration order, not alphabetical");
        assertEquals(List.of(ROOM_A), failure.pendingRooms());
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertEquals(List.of(), stages.stages(), "a room that fails never reaches the capture traversal");

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "tick 0 survives");
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "and so does the absence of a snapshot");
    }

    @Test
    void shouldKeepThePreviousPairWhenARoomFailsAfterATickThatSucceeded() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-M");
        ReadProbe reads = new ReadProbe(ROOM_M, 2L, cause);
        PublicationProbe stages = PublicationProbe.watching();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reads, stages);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);
        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1"),
                stages.stages(), "the first tick captured every room, in declaration order, then assembled");

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);

        assertSame(cause, thrown.getCause());
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, thrown.failure().phase());
        assertEquals(tickAt(1), thrown.failure().lastCompletedTick());
        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1"),
                stages.stages(), "the failed attempt captured nothing at all");
        assertSame(published, coordinator.lastSnapshot().orElseThrow(),
                "the retained publication is the same instance, not an equal one");
        assertEquals(whenTaken, dump(published), "and the same values");
        assertEquals(tickAt(1), coordinator.lastCompletedTick());
    }

    // 2. A capture that fails, with the whole site already advanced

    @Test
    void shouldStopAtTheSecondOfThreeCapturesOnTheFirstTickWithoutPublishingAnything() {
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-M");
        ReadProbe reads = new ReadProbe();
        PublicationProbe stages = PublicationProbe.failingCapture(ROOM_M, 1L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reads, stages);

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        // Every room ran before any of them was captured, and the third was never asked for one.
        int servers = base().servers().size();
        for (RoomCode room : List.of(ROOM_Z, ROOM_M, ROOM_A))
            assertEquals(servers, reads.reads().get(room.value() + "@1"), room.value() + " ran the tick");
        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1"), stages.stages(),
                "ROOM-A was never captured and the candidate was never assembled");

        assertSame(cause, thrown.getCause(), "the direct cause, with nothing on top of it");
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.completedRooms(),
                "every room advanced, the one whose capture failed included");
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(List.of(ROOM_Z), failure.capturedRooms(),
                "two captures were announced above, but the one that threw is not a capture");
        assertEquals(Optional.of(tickAt(1)), failure.targetTick());
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(Optional.of("capture refused in ROOM-M"), failure.causeMessage());

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "no partial tick was confirmed");
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "and no partial candidate published");
    }

    @Test
    void shouldStopAtTheSecondOfThreeCapturesAfterAValidTickAndKeepThePreviousPair() {
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-M");
        PublicationProbe stages = PublicationProbe.failingCapture(ROOM_M, 2L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), stages);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertSame(cause, thrown.getCause());
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.completedRooms());
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(List.of(ROOM_Z), failure.capturedRooms(),
                "the captures of tick 1 belong to tick 1; this attempt obtained one");
        assertEquals(Optional.of(tickAt(2)), failure.targetTick());
        assertEquals(tickAt(1), failure.lastCompletedTick(), "the tick the previous attempt confirmed");
        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1",
                "capture:ROOM-Z@2", "capture:ROOM-M@2"), stages.stages());

        assertSame(published, coordinator.lastSnapshot().orElseThrow(), "tick 1 is still published");
        assertEquals(whenTaken, dump(published));
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
        assertEquals(tickAt(1), coordinator.lastCompletedTick());
    }

    @Test
    void shouldDiagnoseAGlobalFailureAfterTheLastCaptureWithoutNamingAnyRoom() {
        IllegalStateException cause = new IllegalStateException("the candidate does not aggregate");
        PublicationProbe stages = PublicationProbe.failingAssembly(1L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), stages);

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1"),
                stages.stages(), "every room was captured before the candidate was assembled");
        assertSame(cause, thrown.getCause(),
                "no secondary exception replaced the cause while the failure was being diagnosed");
        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, failure.phase());
        assertEquals(Optional.empty(), failure.room(),
                "a failure of the site as a whole invents no failing room");
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.completedRooms());
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.capturedRooms(),
                "the three captures were obtained; what the site refused is the candidate they formed");
        assertEquals(Optional.of(tickAt(1)), failure.targetTick());
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertTrue(failure.describe().contains("SITE_SNAPSHOT_ASSEMBLY"), failure.describe());

        assertEquals(tickAt(0), coordinator.lastCompletedTick());
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
    }

    @Test
    void shouldRefuseIncoherentCandidatesWhenTheyAreAssembledFromRealCaptures() {
        // The assembly phase is a real refusal, not a hypothetical one: these are the same captures a
        // coordinator takes, handed to the same factory method it calls.
        DatacenterSiteDefinition site = threeRooms();
        Map<RoomCode, RoomSimulationSession> sessions =
                new DatacenterSiteSessionFactory().create(site, STEP, RoomSeedPolicy.of(1234L));
        sessions.values().forEach(RoomSimulationSession::step);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        sessions.forEach((code, session) -> captures.put(code, session.captureCurrentStep()));

        Map<RoomCode, DatacenterSimulationStepSnapshot> missingRoom = new LinkedHashMap<>(captures);
        missingRoom.remove(ROOM_A);
        assertEquals("capturesByRoom is missing room 'ROOM-A'",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site, tickAt(1), missingRoom)).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> undeclaredRoom = new LinkedHashMap<>(captures);
        undeclaredRoom.put(new RoomCode("ROOM-99"), captures.get(ROOM_Z));
        assertEquals("capturesByRoom holds room 'ROOM-99', which the site does not declare",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site, tickAt(1), undeclaredRoom)).getMessage());

        // A tick the rooms did not stand on is refused too, naming the first room that disagrees.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DatacenterSiteSnapshot.of(site, tickAt(2), captures))
                .getMessage().contains("captured a different tick"));

        // And the coherent candidate is accepted, so the refusals above are about the defect.
        assertEquals(3, DatacenterSiteSnapshot.of(site, tickAt(1), captures).rooms().size());
    }

    // 3. What a FAILED site keeps, and through recovery

    @Test
    void shouldKeepTheExactPairAndDiagnosisThroughRepeatedReadsAndRejectedAdvances() {
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-M");
        ReadProbe reads = new ReadProbe();
        PublicationProbe stages = PublicationProbe.failingCapture(ROOM_M, 2L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reads, stages);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);
        SiteStepFailure diagnosis = failingStep(coordinator).failure();
        Map<String, Integer> readsAfterFailure = reads.reads();
        List<String> stagesAfterFailure = stages.stages();

        for (int attempt = 0; attempt < 2; attempt++) {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, coordinator::step);
            assertTrue(rejected.getMessage().contains("failed"), rejected.getMessage());
            assertNotSame(cause, rejected, "a rejected call is not the retained failure");
            assertSame(diagnosis, coordinator.lastFailure().orElseThrow(),
                    "attempt " + attempt + " replaced no diagnosis");
            assertSame(published, coordinator.lastSnapshot().orElseThrow(), "attempt " + attempt);
            assertEquals(tickAt(1), coordinator.lastCompletedTick(), "attempt " + attempt);
            assertEquals(readsAfterFailure, reads.reads(), "a rejected call reads no sample");
            assertEquals(stagesAfterFailure, stages.stages(), "and takes no capture");
            assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        }
        // Repeated reads hand back the very same value, with the very same contents.
        for (int read = 0; read < 4; read++)
            assertSame(published, coordinator.lastSnapshot().orElseThrow(), "read " + read);
        assertEquals(whenTaken, dump(published), "nothing was rolled back or recomputed");

        // The snapshot the caller kept survives the recovery and the advances that follow it.
        coordinator.restart();
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
        for (long index = 1; index <= 2; index++) assertEquals(tickAt(index), coordinator.step());
        assertEquals(whenTaken, dump(published), "the retained snapshot still describes its own step");
        assertEquals(1L, published.tick().index());
        assertNotSame(published, coordinator.lastSnapshot().orElseThrow());
        assertEquals(2L, coordinator.lastSnapshot().orElseThrow().tick().index());
    }

    // 4. A rebuild that fails

    @Test
    void shouldKeepEverythingWhenARestartFailsFromActiveWithAPublicationBehindIt() {
        IllegalStateException cause = new IllegalStateException("the sessions cannot be assembled");
        PublicationProbe stages =
                PublicationProbe.failingRestart(SiteRestartFailurePhase.ASSEMBLY, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), stages);
        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertSame(cause, thrown, "a failed restart propagates the original exception unwrapped");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        SiteRestartFailure restartFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, restartFailure.phase());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, restartFailure.previousState());
        assertEquals(tickAt(1), restartFailure.lastCompletedTick());
        assertEquals(IllegalStateException.class, restartFailure.causeType());
        assertTrue(coordinator.lastFailure().isEmpty(), "no advance had failed, so none is reported");

        // Nothing of the site moved: same tick, same snapshot instance, same contents.
        assertEquals(tickAt(1), coordinator.lastCompletedTick());
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertEquals(whenTaken, dump(published));

        // A later restart without the induced failure rebuilds normally.
        DatacenterSiteCoordinator healthy = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L));
        healthy.step();
        healthy.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, healthy.state());
        assertEquals(Optional.empty(), healthy.lastSnapshot());
    }

    @Test
    void shouldKeepTheAdvanceDiagnosisAndThePairWhenARestartFailsFromFailed() {
        IllegalStateException captureCause = new IllegalStateException("capture refused in ROOM-M");
        IllegalStateException restartCause = new IllegalStateException("the candidate cannot be verified");
        AtomicReference<Boolean> restarting = new AtomicReference<>(false);
        SitePublicationObserver probe = new SitePublicationObserver() {

            @Override
            public void beforeCapture(RoomCode room, SimulationTick tick) {
                if (room.equals(ROOM_M) && tick.index() == 2L) throw captureCause;
            }

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (restarting.get() && stage == SiteRestartFailurePhase.VERIFICATION) throw restartCause;
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);
        SiteStepFailure advanceFailure = failingStep(coordinator).failure();
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());

        restarting.set(true);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertSame(restartCause, thrown, "unwrapped, and not the advance failure");
        assertNotSame(captureCause, thrown);
        SiteRestartFailure restartFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.VERIFICATION, restartFailure.phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, restartFailure.previousState());
        assertEquals(tickAt(1), restartFailure.lastCompletedTick());
        // The two diagnoses live side by side and neither overwrote the other.
        assertSame(advanceFailure, coordinator.lastFailure().orElseThrow());
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, advanceFailure.phase());
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertEquals(whenTaken, dump(published));
        assertEquals(tickAt(1), coordinator.lastCompletedTick());

        // And a restart that is allowed to finish clears both and publishes nothing.
        restarting.set(false);
        coordinator.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
        assertTrue(coordinator.lastFailure().isEmpty());
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(tickAt(1), coordinator.step());
    }

    @Test
    void shouldReportARestartThatFailsWithNoPublicationBehindIt() {
        IllegalStateException cause = new IllegalStateException("the sessions cannot be assembled");
        PublicationProbe stages =
                PublicationProbe.failingRestart(SiteRestartFailurePhase.ASSEMBLY, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), stages);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertSame(cause, thrown);
        assertEquals(List.of("restart:ASSEMBLY"), stages.stages(),
                "the rebuild stopped in its first stage and never reached the check");
        SiteRestartFailure restartFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, restartFailure.phase());
        assertEquals(DatacenterSiteCoordinator.State.READY, restartFailure.previousState(),
                "the state the site was in when the rebuild was asked for");
        assertEquals(tickAt(0), restartFailure.lastCompletedTick());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "there was nothing to keep");
        assertEquals(tickAt(0), coordinator.lastCompletedTick());
        assertTrue(coordinator.lastFailure().isEmpty(), "a failed restart is not a failed advance");
    }

    // 5. Reentrancy, now also from inside the preparation of a publication

    @Test
    void shouldRejectAnAdvanceAndARestartAskedForWhileACaptureIsBeingTaken() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<IllegalStateException> rejections = new ArrayList<>();
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeCapture(RoomCode room, SimulationTick tick) {
                if (!room.equals(ROOM_M) || tick.index() != 1L) return;
                DatacenterSiteCoordinator site = holder.get();
                rejections.add(assertThrows(IllegalStateException.class, site::step));
                rejections.add(assertThrows(IllegalStateException.class, site::restart));
                // Mid-preparation the site still shows what it published before, and nothing else.
                assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
                assertEquals(tickAt(0), site.lastCompletedTick());
                assertEquals(Optional.empty(), site.lastSnapshot());
                assertTrue(site.lastFailure().isEmpty(), "a rejected call diagnoses nothing");
                assertTrue(site.lastRestartFailure().isEmpty());
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        // Swallowed, so the guard held and the outer attempt finished normally.
        assertEquals(tickAt(1), coordinator.step());

        assertEquals(2, rejections.size(), "both nested calls were rejected");
        assertTrue(rejections.getFirst().getMessage().contains("already advancing"),
                rejections.getFirst().getMessage());
        assertTrue(rejections.getLast().getMessage().contains("cannot be restarted"),
                rejections.getLast().getMessage());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state());
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
        assertTrue(coordinator.lastFailure().isEmpty());
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(tickAt(2), coordinator.step(), "and the site goes on advancing");
    }

    @Test
    void shouldFailOnlyTheOuterAttemptWhenAReentrantRejectionEscapesTheAssembly() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<IllegalStateException> rejections = new ArrayList<>();
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeAssembly(SimulationTick tick) {
                if (tick.index() != 2L) return;
                try {
                    holder.get().step();
                } catch (IllegalStateException rejected) {
                    rejections.add(rejected);
                    throw rejected;
                }
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        DatacenterSiteCoordinationException thrown = failingStep(coordinator);

        assertEquals(1, rejections.size(), "the nested advance was rejected exactly once");
        assertSame(rejections.getFirst(), thrown.getCause(), "the rejection is the direct cause");
        assertTrue(thrown.getCause().getMessage().contains("already advancing"),
                thrown.getCause().getMessage());
        // The outer attempt is diagnosed by where it was, which is the assembly, not a room.
        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, thrown.failure().phase());
        assertEquals(Optional.empty(), thrown.failure().room());
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), thrown.failure().completedRooms());
        assertEquals(List.of(), thrown.failure().pendingRooms());
        assertEquals(Optional.of(tickAt(2)), thrown.failure().targetTick());

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertSame(published, coordinator.lastSnapshot().orElseThrow(), "tick 1 is still published");
        assertEquals(tickAt(1), coordinator.lastCompletedTick());
        assertTrue(coordinator.lastRestartFailure().isEmpty(), "a rejected advance is not a restart");

        // A call rejected because the site is FAILED alters none of it.
        assertThrows(IllegalStateException.class, coordinator::step);
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertSame(thrown.failure(), coordinator.lastFailure().orElseThrow());
    }

    // 6. Reentrancy from inside a restart

    /**
     * Calls back into the site from inside one restart stage, once, and then fails that stage.
     *
     * <p>Three things make it a usable witness. It <b>disarms itself before</b> the nested call, so a
     * nested restart cannot recurse without end even when nothing rejects it. It records whether the
     * nested call was rejected and whether it returned, which are different outcomes. And it throws its
     * own sentinel <b>whatever happened</b>, so the outer restart fails in the same stage either way:
     * what the assertions compare is the rejection against the sentinel, never one standing in for the
     * other.
     *
     * <p>The sentinel is of a different type from a rejection on purpose. A test that accepted any
     * {@link IllegalStateException} as proof could pass while the nested call ran to completion.
     */
    private static final class ReentrantRestartProbe implements SitePublicationObserver {

        private final AtomicReference<DatacenterSiteCoordinator> site = new AtomicReference<>();
        private final List<String> stages = new ArrayList<>();
        private final SiteRestartFailurePhase target;
        private final boolean nestedStep;
        private final RuntimeException sentinel;
        private boolean armed = true;
        private IllegalStateException rejection;
        private boolean nestedReturned;

        ReentrantRestartProbe(SiteRestartFailurePhase target, boolean nestedStep,
                RuntimeException sentinel) {
            this.target = target;
            this.nestedStep = nestedStep;
            this.sentinel = sentinel;
        }

        void watch(DatacenterSiteCoordinator coordinator) {
            site.set(coordinator);
        }

        /** Stops it interfering at all, so the same coordinator can be recovered afterwards. */
        void disarm() {
            armed = false;
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            stages.add("restart:" + stage);
            if (!armed || stage != target) return;
            armed = false;
            DatacenterSiteCoordinator coordinator = site.get();
            try {
                if (nestedStep) coordinator.step();
                else coordinator.restart();
                nestedReturned = true;
            } catch (IllegalStateException rejected) {
                rejection = rejected;
            }
            throw sentinel;
        }

        List<String> stages() {
            return List.copyOf(stages);
        }

        IllegalStateException rejection() {
            return rejection;
        }

        boolean nestedReturned() {
            return nestedReturned;
        }
    }

    /**
     * Crosses one restart stage with one nested operation, and checks what the rejection leaves behind.
     *
     * <p>The site stands {@code ACTIVE} on tick 1 with that tick published. The nested call must be
     * rejected before it touches anything, the outer restart must fail with the sentinel in its real
     * stage, and the published pair must come out of it the same two instances it went in with.
     *
     * @param stage restart stage the nested call is made from
     * @param nestedStep whether the nested call is an advance; a rebuild otherwise
     * @param rejected phrase the rejection is expected to explain itself with
     */
    private static void assertNestedCallDuringARestartChangesNothing(
            SiteRestartFailurePhase stage, boolean nestedStep, String rejected) {
        String scenario = " [nested " + (nestedStep ? "step()" : "restart()") + " during " + stage + "]";
        // A type a rejection never has, so neither can be mistaken for the other.
        IllegalArgumentException sentinel = new IllegalArgumentException("induced after the nested call");
        ReadProbe reads = new ReadProbe();
        ReentrantRestartProbe probe = new ReentrantRestartProbe(stage, nestedStep, sentinel);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reads, probe);
        probe.watch(coordinator);

        coordinator.step();
        SimulationTick publishedTick = coordinator.lastCompletedTick();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);
        Map<String, Integer> readsAfterTheTick = reads.reads();
        List<String> stagesAfterTheTick = probe.stages();

        IllegalArgumentException thrown =
                assertThrows(IllegalArgumentException.class, coordinator::restart);

        // The nested call was refused, and refused before it did anything.
        assertNotNull(probe.rejection(), "the nested call was not rejected" + scenario);
        assertFalse(probe.nestedReturned(), "the nested call ran to completion" + scenario);
        assertTrue(probe.rejection().getMessage().contains(rejected),
                probe.rejection().getMessage() + scenario);
        assertNotSame(sentinel, probe.rejection(), "the rejection is not the induced failure" + scenario);

        // Only the outer restart is an attempt, and it failed in its real stage, unwrapped.
        assertSame(sentinel, thrown, "the outer restart propagates the induced exception" + scenario);
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state(), scenario);
        SiteRestartFailure failure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(stage, failure.phase(), scenario);
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, failure.previousState(), scenario);
        assertEquals(publishedTick, failure.lastCompletedTick(), scenario);
        assertEquals(IllegalArgumentException.class, failure.causeType(), scenario);
        assertTrue(coordinator.lastFailure().isEmpty(),
                "no advance failed, so no advance diagnosis" + scenario);

        // The published pair is the same two instances, with the same contents.
        assertSame(publishedTick, coordinator.lastCompletedTick(), "the published tick" + scenario);
        assertSame(published, coordinator.lastSnapshot().orElseThrow(), "the published snapshot" + scenario);
        assertEquals(whenTaken, dump(published), "the contents of the snapshot" + scenario);
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index(), scenario);

        // The nested attempt read nothing, captured nothing and added no stage of its own.
        assertEquals(readsAfterTheTick, reads.reads(), "the nested attempt read a sample" + scenario);
        List<String> expectedStages = new ArrayList<>(stagesAfterTheTick);
        expectedStages.add("restart:" + SiteRestartFailurePhase.ASSEMBLY);
        if (stage == SiteRestartFailurePhase.VERIFICATION)
            expectedStages.add("restart:" + SiteRestartFailurePhase.VERIFICATION);
        assertEquals(expectedStages, probe.stages(), "the nested attempt added a stage" + scenario);

        // With the probe out of the way the same coordinator recovers, and the old snapshot survives.
        probe.disarm();
        coordinator.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(), scenario);
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), scenario);
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), scenario);
        assertTrue(coordinator.lastFailure().isEmpty(), scenario);
        assertTrue(coordinator.lastRestartFailure().isEmpty(), scenario);
        assertEquals(tickAt(1), coordinator.step(), scenario);
        DatacenterSiteSnapshot afterRecovery = coordinator.lastSnapshot().orElseThrow();
        assertEquals(1L, afterRecovery.tick().index(), scenario);
        assertNotSame(published, afterRecovery, scenario);
        assertEquals(whenTaken, dump(published), "the snapshot the caller kept" + scenario);
    }

    @Test
    void shouldRejectAnAdvanceAskedForWhileTheSessionsAreBeingAssembled() {
        assertNestedCallDuringARestartChangesNothing(
                SiteRestartFailurePhase.ASSEMBLY, true, "cannot advance");
    }

    @Test
    void shouldRejectAnAdvanceAskedForWhileTheCandidateIsBeingVerified() {
        assertNestedCallDuringARestartChangesNothing(
                SiteRestartFailurePhase.VERIFICATION, true, "cannot advance");
    }

    @Test
    void shouldRejectARestartAskedForWhileTheSessionsAreBeingAssembled() {
        assertNestedCallDuringARestartChangesNothing(
                SiteRestartFailurePhase.ASSEMBLY, false, "cannot be restarted again");
    }

    @Test
    void shouldRejectARestartAskedForWhileTheCandidateIsBeingVerified() {
        assertNestedCallDuringARestartChangesNothing(
                SiteRestartFailurePhase.VERIFICATION, false, "cannot be restarted again");
    }

    @Test
    void shouldLetTheOuterRestartFinishWhenTheObserverSwallowsTheNestedRejections() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<IllegalStateException> rejections = new ArrayList<>();
        boolean[] fired = {false};
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (fired[0] || stage != SiteRestartFailurePhase.ASSEMBLY) return;
                fired[0] = true;
                DatacenterSiteCoordinator site = holder.get();

                rejections.add(assertThrows(IllegalStateException.class, site::step));
                // Mid-rebuild the site still shows what it published and diagnoses nothing.
                assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
                assertEquals(tickAt(1), site.lastCompletedTick());
                assertEquals(1L, site.lastSnapshot().orElseThrow().tick().index());
                assertTrue(site.lastFailure().isEmpty(), "a rejected call diagnoses nothing");
                assertTrue(site.lastRestartFailure().isEmpty());

                // A second nested operation, to show the guard is still standing after the first.
                rejections.add(assertThrows(IllegalStateException.class, site::restart));
                assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
                assertEquals(tickAt(1), site.lastCompletedTick());
                assertEquals(1L, site.lastSnapshot().orElseThrow().tick().index());
                assertTrue(site.lastRestartFailure().isEmpty());
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        // Swallowed, so the guard held and the outer rebuild finished.
        coordinator.restart();

        assertEquals(2, rejections.size(), "both nested calls were rejected");
        assertTrue(rejections.getFirst().getMessage().contains("cannot advance"),
                rejections.getFirst().getMessage());
        assertTrue(rejections.getLast().getMessage().contains("cannot be restarted again"),
                rejections.getLast().getMessage());
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick());
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "a rebuilt site publishes nothing");
        assertTrue(coordinator.lastFailure().isEmpty(), "and carries no diagnosis");
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(whenTaken, dump(published), "what the caller kept is untouched");
        assertEquals(tickAt(1), coordinator.step(), "and the site advances again from the origin");
    }

    @Test
    void shouldFailOnlyTheOuterRestartWhenTheNestedRejectionEscapes() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<IllegalStateException> rejections = new ArrayList<>();
        boolean[] fired = {false};
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (fired[0] || stage != SiteRestartFailurePhase.VERIFICATION) return;
                fired[0] = true;
                try {
                    holder.get().restart();
                } catch (IllegalStateException rejected) {
                    rejections.add(rejected);
                    throw rejected;
                }
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        coordinator.step();
        SimulationTick publishedTick = coordinator.lastCompletedTick();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertEquals(1, rejections.size(), "the nested rebuild was rejected exactly once");
        assertSame(rejections.getFirst(), thrown,
                "the rejection itself travels out, unwrapped, as the failure of the outer rebuild");
        assertTrue(thrown.getMessage().contains("cannot be restarted again"), thrown.getMessage());
        SiteRestartFailure failure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.VERIFICATION, failure.phase(),
                "the outer rebuild is diagnosed by the stage it was really in");
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, failure.previousState());
        assertEquals(publishedTick, failure.lastCompletedTick());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertEquals(whenTaken, dump(published));
        assertTrue(coordinator.lastFailure().isEmpty(), "no advance was attempted");
    }

    @Test
    void shouldKeepBothDiagnosesWhenANestedRejectionEscapesARestartAskedForFromFailed() {
        // A nested advance would be refused here by the FAILED state alone, which would prove nothing
        // about the rebuild guard. A nested rebuild is the one that is legal from FAILED, and the one
        // that would replace the sessions and the publication the outer rebuild still depends on.
        IllegalStateException captureCause = new IllegalStateException("capture refused in ROOM-M");
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<IllegalStateException> rejections = new ArrayList<>();
        boolean[] fired = {false};
        SitePublicationObserver probe = new SitePublicationObserver() {

            @Override
            public void beforeCapture(RoomCode room, SimulationTick tick) {
                if (room.equals(ROOM_M) && tick.index() == 2L) throw captureCause;
            }

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (fired[0] || stage != SiteRestartFailurePhase.ASSEMBLY) return;
                fired[0] = true;
                try {
                    holder.get().restart();
                } catch (IllegalStateException rejected) {
                    rejections.add(rejected);
                    throw rejected;
                }
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);
        holder.set(coordinator);

        coordinator.step();
        SimulationTick publishedTick = coordinator.lastCompletedTick();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);
        SiteStepFailure advanceFailure = failingStep(coordinator).failure();
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertEquals(1, rejections.size());
        assertSame(rejections.getFirst(), thrown, "the rejection travels out unwrapped");
        assertNotSame(captureCause, thrown, "and it is not the failure that stopped the advance");
        SiteRestartFailure restartFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, restartFailure.phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, restartFailure.previousState());
        assertEquals(publishedTick, restartFailure.lastCompletedTick());

        // Both diagnoses and the published pair survive, by identity.
        assertSame(advanceFailure, coordinator.lastFailure().orElseThrow());
        assertSame(publishedTick, coordinator.lastCompletedTick());
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertEquals(whenTaken, dump(published));
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
    }

    @Test
    void shouldNotFabricateASnapshotWhenARestartFailsAtTheOrigin() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        boolean[] fired = {false};
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (fired[0]) return;
                fired[0] = true;
                try {
                    holder.get().step();
                } catch (IllegalStateException rejected) {
                    throw rejected;
                }
            }
        };
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, coordinator::restart);

        assertTrue(thrown.getMessage().contains("cannot advance"), thrown.getMessage());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(Optional.empty(), coordinator.lastSnapshot(),
                "a site that never completed a tick publishes nothing, failure or not");
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "and stays at the origin");
        SiteRestartFailure failure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, failure.phase());
        assertEquals(DatacenterSiteCoordinator.State.READY, failure.previousState());
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertTrue(coordinator.lastFailure().isEmpty(), "no advance was attempted");
    }
}

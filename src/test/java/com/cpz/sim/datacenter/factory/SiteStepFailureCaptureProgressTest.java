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
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How far the captures of a failed site step got: {@link SiteStepFailure#capturedRooms()} per phase.
 *
 * <h2>Evidence</h2>
 * <p>Four of the seven phases are reached by a <b>real coordinator</b> here, through the interfaces the
 * site already has: {@code TARGET_PREPARATION} through the arithmetic of the tick, {@code ROOM_EXECUTION}
 * through a {@link WorkloadReadObserver}, and {@code ROOM_CAPTURE} and {@code SITE_SNAPSHOT_ASSEMBLY}
 * through a {@link SitePublicationObserver}. The other three — {@code ROOM_READINESS_CHECK},
 * {@code RETURNED_TICK_CHECK} and {@code ROOM_CLOCK_CHECK} — need a room that disagrees with the clock a
 * coordinator just set, which a coordinator that owns its sessions cannot produce and which no
 * observer can inject. Those are covered by <b>building the diagnosis directly</b>, with components as
 * coherent as the ones a real attempt would record. Each test says which of the two it is, and the
 * coordinator is not changed to make any of them inducible.
 *
 * <p>Expectations are written out as literals. Nothing here recomputes the rule under test from the
 * other components, which would pass whatever that rule happened to be.
 *
 * @author CPZ
 */
class SiteStepFailureCaptureProgressTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);

    /** Declared out of alphabetical order on purpose: C, A, B is the order every traversal follows. */
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final List<RoomCode> DECLARED = List.of(ROOM_C, ROOM_A, ROOM_B);

    /** The same type and the same text in every phase, so only the point of execution can tell them apart. */
    private static final String SAME_TEXT = "the same failure, raised somewhere else";

    // Fixtures

    private static DatacenterDefinition room(String roomCode) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
    }

    /**
     * A room with no coupled room-air model, which is what bounds a tick to one day.
     *
     * <p>It exists only so a step long enough to overflow the elapsed time is accepted, which is the
     * one way the arithmetic of the coordinator, and nothing else, can be made to fail. Same shape as
     * the fixture {@code DatacenterSiteCoordinatorIntegrationTest} uses for that boundary.
     */
    private static DatacenterDefinition uncoupledRoom(String roomCode) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, null, null, base.alertPolicy());
    }

    private static DatacenterSiteDefinition site(String... roomCodes) {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : roomCodes) rooms.add(new RoomScopedDatacenterDefinition(room(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    /** The site of the worked example: three rooms declared C, A, B. */
    private static DatacenterSiteDefinition siteCAB() {
        return site("ROOM-C", "ROOM-A", "ROOM-B");
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    private static DatacenterSiteCoordinationException failingStep(DatacenterSiteCoordinator coordinator) {
        return assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
    }

    /** Throws a prepared instance when one room reads its workload at one tick, by value only. */
    private record FailingRead(RoomCode room, long tick, RuntimeException failure)
            implements WorkloadReadObserver {

        @Override
        public void onWorkloadRead(RoomCode reading, SimulationTick at) {
            if (reading.equals(room) && at.index() == tick) throw failure;
        }
    }

    /**
     * Fails one capture, or the assembly, at the real point where it is about to happen.
     *
     * <p>The failure is induced <b>just before entering</b> the operation, which is where the attempt
     * already stands in its phase. For the capture of a room that means the room is the one the
     * traversal stopped on and its capture was never taken — the same thing the real operation failing
     * would mean for the diagnosis.
     */
    private record FailingStage(RoomCode capture, boolean assembly, RuntimeException failure)
            implements SitePublicationObserver {

        static FailingStage beforeCaptureOf(RoomCode room, RuntimeException failure) {
            return new FailingStage(room, false, failure);
        }

        static FailingStage beforeAssembly(RuntimeException failure) {
            return new FailingStage(null, true, failure);
        }

        @Override
        public void beforeCapture(RoomCode capturing, SimulationTick tick) {
            if (capturing.equals(capture)) throw failure;
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            if (assembly) throw failure;
        }
    }

    /**
     * Builds a diagnosis of a phase no observer can reach, with the components a real attempt records.
     *
     * @param phase the phase being described
     * @param room the room it names, or {@code null} for a global failure
     * @param completed the rooms that completed the advancing traversal
     * @param pending the rooms that did not run
     */
    private static SiteStepFailure built(SiteStepFailurePhase phase, RoomCode room,
            List<RoomCode> completed, List<RoomCode> pending) {
        return new SiteStepFailure(phase, tickAt(0), Optional.of(tickAt(1)),
                Optional.ofNullable(room), completed, pending,
                Optional.empty(), Optional.empty(),
                IllegalStateException.class, Optional.of(SAME_TEXT));
    }

    // 1. The worked example of the contract, on a real coordinator

    @Test
    void shouldReportOnlyTheRoomCapturedBeforeTheOneThatFailed() {
        // Real execution. Declared C, A, B; the capture of A — the middle room — is the one that fails.
        IllegalStateException cause = new IllegalStateException(SAME_TEXT);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L), FailingStage.beforeCaptureOf(ROOM_A, cause));

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.completedRooms(),
                "every room advanced before any was captured");
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(Optional.of(ROOM_A), failure.room());
        assertEquals(List.of(ROOM_C), failure.capturedRooms(),
                "only the room declared before the failing one handed over a capture");

        assertSame(cause, thrown.getCause(), "the original cause, with nothing on top of it");
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "no partial value was published");
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
    }

    @Test
    void shouldReportEveryRoomCapturedWhenTheSameSiteFailsAssemblingTheSnapshot() {
        // Real execution, same site and same declaration order as the test above.
        IllegalStateException cause = new IllegalStateException(SAME_TEXT);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L), FailingStage.beforeAssembly(cause));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, failure.phase());
        assertEquals(Optional.empty(), failure.room(), "a global failure names no room");
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.completedRooms());
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.capturedRooms(),
                "the three captures were taken; the candidate they formed is what was refused");

        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "and none of it was published");
    }

    // 2. The ends of the capture traversal

    @Test
    void shouldReportNoCaptureWhenTheFirstDeclaredRoomIsTheOneThatFails() {
        // Real execution.
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeCaptureOf(ROOM_C, new IllegalStateException(SAME_TEXT)));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(Optional.of(ROOM_C), failure.room());
        assertEquals(List.of(), failure.capturedRooms(), "the traversal stopped on its first room");
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.completedRooms(),
                "which takes nothing away from the advance");
    }

    @Test
    void shouldLeaveOutTheLastDeclaredRoomWhenItIsTheOneThatFails() {
        // Real execution.
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeCaptureOf(ROOM_B, new IllegalStateException(SAME_TEXT)));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(Optional.of(ROOM_B), failure.room());
        assertEquals(List.of(ROOM_C, ROOM_A), failure.capturedRooms(),
                "the last room is never captured, and the assembly was never reached");
        assertFalse(failure.capturedRooms().contains(ROOM_B), "the failing room is not a captured one");
    }

    @Test
    void shouldReportNoCaptureForTheOnlyRoomOfASingleRoomSite() {
        // Real execution.
        RoomCode only = new RoomCode("ROOM-ONLY");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site("ROOM-ONLY"), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeCaptureOf(only, new IllegalStateException(SAME_TEXT)));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(List.of(only), failure.completedRooms());
        assertEquals(List.of(), failure.capturedRooms());
    }

    @Test
    void shouldReportTheOnlyRoomOfASingleRoomSiteAsCapturedWhenTheAssemblyFails() {
        // Real execution.
        RoomCode only = new RoomCode("ROOM-ONLY");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site("ROOM-ONLY"), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeAssembly(new IllegalStateException(SAME_TEXT)));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(List.of(only), failure.capturedRooms());
        assertEquals(Optional.empty(), failure.room());
    }

    // 3. The five phases before capturing report nothing, however far the advance got

    @Test
    void shouldReportNoCaptureWhileTheTargetIsStillBeingComputed() {
        // Real execution: the elapsed time of the second tick overflows, before any room is touched.
        // The same boundary is covered by DatacenterSiteCoordinatorIntegrationTest; what is new here
        // is that the progress of the captures is empty without a target having been fabricated.
        Duration huge = Duration.ofSeconds(Long.MAX_VALUE / 2 + 1);
        RoomCode only = new RoomCode("ROOM-ONLY");
        DatacenterSiteDefinition uncoupled = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(uncoupledRoom("ROOM-ONLY"))));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(uncoupled, huge, RoomSeedPolicy.of(1234L));

        coordinator.step();
        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(SiteStepFailurePhase.TARGET_PREPARATION, failure.phase());
        assertEquals(Optional.empty(), failure.targetTick(), "no target was computed");
        assertEquals(List.of(), failure.capturedRooms());
        assertEquals(List.of(), failure.completedRooms());
        assertEquals(List.of(only), failure.pendingRooms());
    }

    @Test
    void shouldReportNoCaptureWhenARoomFailsWhileItRunsAfterOthersAlreadyAdvanced() {
        // Real execution: the middle room of C, A, B throws while it reads its workload.
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                new FailingRead(ROOM_A, 1L, new IllegalStateException(SAME_TEXT)));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, failure.phase());
        assertEquals(List.of(ROOM_C), failure.completedRooms(), "one room did advance");
        assertEquals(List.of(ROOM_B), failure.pendingRooms());
        assertEquals(Optional.of(ROOM_A), failure.room());
        assertEquals(List.of(), failure.capturedRooms(),
                "a room that advanced has not been captured: capturing had not started");
    }

    @Test
    void shouldReportNoCaptureWhenARoomIsNotStandingOnTheConfirmedTick() {
        // Built directly: no observer can leave a room off the clock the coordinator just set.
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_READINESS_CHECK, ROOM_A,
                List.of(), DECLARED);

        assertEquals(List.of(), failure.capturedRooms());
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.pendingRooms(),
                "the room this failure names is pending, not captured");
    }

    @Test
    void shouldReportNoCaptureWhenTheTickARoomReturnedDisagrees() {
        // Built directly: a session that returns a tick other than the one it was asked for.
        SiteStepFailure failure = built(SiteStepFailurePhase.RETURNED_TICK_CHECK, ROOM_A,
                List.of(ROOM_C), List.of(ROOM_B));

        assertEquals(List.of(), failure.capturedRooms());
    }

    @Test
    void shouldReportNoCaptureWhenTheClockOfARoomDisagreesAfterItReturned() {
        // Built directly: a session whose live clock disagrees with the tick it just returned.
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_CLOCK_CHECK, ROOM_A,
                List.of(ROOM_C), List.of(ROOM_B));

        assertEquals(List.of(), failure.capturedRooms());
    }

    @Test
    void shouldReportNoCaptureInAnyPhaseThatPrecedesCapturing() {
        // Built directly, with the advance as far along as each phase allows: whichever of the five it
        // is, and however many rooms are behind it, none of them was captured.
        List<SiteStepFailure> beforeCapturing = List.of(
                built(SiteStepFailurePhase.TARGET_PREPARATION, null, List.of(), DECLARED),
                built(SiteStepFailurePhase.ROOM_READINESS_CHECK, ROOM_B, List.of(), DECLARED),
                built(SiteStepFailurePhase.ROOM_EXECUTION, ROOM_B, List.of(ROOM_C, ROOM_A), List.of()),
                built(SiteStepFailurePhase.RETURNED_TICK_CHECK, ROOM_B, List.of(ROOM_C, ROOM_A), List.of()),
                built(SiteStepFailurePhase.ROOM_CLOCK_CHECK, ROOM_B, List.of(ROOM_C, ROOM_A), List.of()));

        for (SiteStepFailure failure : beforeCapturing)
            assertEquals(List.of(), failure.capturedRooms(), failure.phase().toString());
        assertEquals(5, beforeCapturing.size(), "the five phases that precede ROOM_CAPTURE");
    }

    // 4. The same failure in different phases is told apart by the phase alone

    @Test
    void shouldTellTheProgressApartForFailuresOfTheSameTypeAndMessage() {
        // Real execution: one type, one text, three points of execution, three different answers.
        DatacenterSiteCoordinator advancing = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                new FailingRead(ROOM_B, 1L, new IllegalStateException(SAME_TEXT)));
        DatacenterSiteCoordinator capturing = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeCaptureOf(ROOM_B, new IllegalStateException(SAME_TEXT)));
        DatacenterSiteCoordinator assembling = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeAssembly(new IllegalStateException(SAME_TEXT)));

        SiteStepFailure inAdvance = failingStep(advancing).failure();
        SiteStepFailure inCapture = failingStep(capturing).failure();
        SiteStepFailure inAssembly = failingStep(assembling).failure();

        for (SiteStepFailure failure : List.of(inAdvance, inCapture, inAssembly)) {
            assertEquals(IllegalStateException.class, failure.causeType());
            assertEquals(Optional.of(SAME_TEXT), failure.causeMessage());
        }
        assertEquals(List.of(), inAdvance.capturedRooms());
        assertEquals(List.of(ROOM_C, ROOM_A), inCapture.capturedRooms());
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), inAssembly.capturedRooms());
    }

    // 5. The list is unmodifiable, stable, and derived rather than stored

    @Test
    void shouldReturnAnUnmodifiableListThatLaterChangesToTheInputCannotReach() {
        List<RoomCode> completed = new ArrayList<>(List.of(ROOM_C, ROOM_A, ROOM_B));
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_CAPTURE, ROOM_B, completed, List.of());

        completed.clear();

        assertEquals(List.of(ROOM_C, ROOM_A), failure.capturedRooms());
        assertThrows(UnsupportedOperationException.class, () -> failure.capturedRooms().add(ROOM_B));
        assertThrows(UnsupportedOperationException.class, () -> failure.capturedRooms().clear());
    }

    @Test
    void shouldAnswerTheSameOnEveryCallAndLeaveTheOtherComponentsAlone() {
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_CAPTURE, ROOM_A,
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());

        List<RoomCode> first = failure.capturedRooms();
        List<RoomCode> second = failure.capturedRooms();

        assertEquals(first, second, "a derived query answers the same thing every time");
        assertEquals(List.of(ROOM_C), second);
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), failure.completedRooms(), "nothing else moved");
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(Optional.of(ROOM_A), failure.room());
    }

    @Test
    void shouldKeepTwoDiagnosesOfTheSameShapeEqualAndIndependent() {
        SiteStepFailure one = built(SiteStepFailurePhase.ROOM_CAPTURE, ROOM_A,
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());
        SiteStepFailure other = built(SiteStepFailurePhase.ROOM_CAPTURE, ROOM_A,
                new ArrayList<>(List.of(ROOM_C, ROOM_A, ROOM_B)), List.of());

        assertEquals(one, other, "the derived query adds no component to the record");
        assertEquals(one.hashCode(), other.hashCode());
        assertEquals(one.capturedRooms(), other.capturedRooms());
    }

    // 6. A diagnosis no coordinator produces is answered, not thrown on

    @Test
    void shouldReportNoCaptureWhenAHandBuiltDiagnosisNamesARoomThatNeverAdvanced() {
        // Built directly, and deliberately incoherent: ROOM_CAPTURE is only reached once every room
        // advanced, so a named room outside the completed ones is a state the coordinator cannot
        // produce. The query answers instead of throwing, because describe() runs inside the
        // constructor of the coordination exception, where a secondary failure would eclipse the cause.
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_CAPTURE, new RoomCode("ROOM-NOWHERE"),
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());

        assertEquals(List.of(), failure.capturedRooms(), "nothing is claimed as captured");

        DatacenterSiteCoordinationException thrown =
                new DatacenterSiteCoordinationException(failure, new IllegalStateException(SAME_TEXT));
        assertEquals(failure.describe(), thrown.getMessage(), "and describing it still works");
    }

    @Test
    void shouldReportNoCaptureWhenAHandBuiltCapturePhaseNamesNoRoomAtAll() {
        // Built directly and incoherent as well: without a named room there is no point at which the
        // traversal stopped, so no room can be claimed to have been captured before it.
        SiteStepFailure failure = built(SiteStepFailurePhase.ROOM_CAPTURE, null,
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());

        assertEquals(List.of(), failure.capturedRooms());
    }

    // 7. The rendering keeps what it had, and gains detail only where capturing happens

    @Test
    void shouldDescribeTheCapturedRoomsOnlyInThePublicationPhases() {
        SiteStepFailure advancing = built(SiteStepFailurePhase.ROOM_EXECUTION, ROOM_A,
                List.of(ROOM_C), List.of(ROOM_B));
        SiteStepFailure capturing = built(SiteStepFailurePhase.ROOM_CAPTURE, ROOM_A,
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());
        SiteStepFailure assembling = built(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, null,
                List.of(ROOM_C, ROOM_A, ROOM_B), List.of());

        // What every description already carried is still there, in all three.
        for (SiteStepFailure failure : List.of(advancing, capturing, assembling)) {
            String text = failure.describe();
            assertTrue(text.startsWith("site step failed during " + failure.phase()), text);
            assertTrue(text.contains("last confirmed tick 0"), text);
            assertTrue(text.contains("target tick 1"), text);
            assertTrue(text.contains("completed "), text);
            assertTrue(text.contains("pending "), text);
            assertTrue(text.endsWith(IllegalStateException.class.getName() + ": " + SAME_TEXT), text);
        }

        assertFalse(advancing.describe().contains("captured"),
                "a phase that captured nothing says nothing about captures: " + advancing.describe());
        assertTrue(capturing.describe().contains("captured [ROOM-C]"), capturing.describe());
        assertTrue(assembling.describe().contains("captured [ROOM-C, ROOM-A, ROOM-B]"),
                assembling.describe());
    }

    @Test
    void shouldUseTheDescriptionOfTheDiagnosisAsTheMessageOfTheThrownException() {
        // Real execution: the exception a failing capture throws renders the diagnosis it carries.
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(siteCAB(), STEP,
                RoomSeedPolicy.of(1234L),
                FailingStage.beforeCaptureOf(ROOM_B, new IllegalStateException(SAME_TEXT)));

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);

        assertEquals(thrown.failure().describe(), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("captured [ROOM-C, ROOM-A]"), thrown.getMessage());
    }
}

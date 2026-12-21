package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The diagnosis of a failed site step: phases, times, room lists, cause and immutability.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorDiagnosisTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");

    /** Fails one room at one tick by throwing a prepared instance; it observes by value only. */
    private record FailingProbe(RoomCode failingRoom, long failingTick, RuntimeException failure)
            implements WorkloadReadObserver {

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            if (room.equals(failingRoom) && tick.index() == failingTick) throw failure;
        }
    }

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

    private static DatacenterSiteDefinition site(String... roomCodes) {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : roomCodes) rooms.add(new RoomScopedDatacenterDefinition(room(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** A diagnosis of a room-scoped failure, where no temporal disagreement is involved. */
    private static SiteStepFailure inRoom(
            SimulationTick lastCompleted,
            SimulationTick target,
            RoomCode room,
            List<RoomCode> completed,
            List<RoomCode> pending,
            String causeMessage
    ) {
        return new SiteStepFailure(SiteStepFailurePhase.ROOM_EXECUTION, lastCompleted,
                Optional.of(target), Optional.of(room), completed, pending,
                Optional.empty(), Optional.empty(),
                IllegalStateException.class, Optional.ofNullable(causeMessage));
    }

    /** Advances a coordinator that is expected to fail, and returns the thrown exception. */
    private static DatacenterSiteCoordinationException failingStep(DatacenterSiteCoordinator coordinator) {
        return assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
    }

    // 1. A room failing in the middle of a traversal

    @Test
    void shouldDiagnoseARoomFailingInTheMiddleOfTheSecondTick() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-B");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-A", "ROOM-B", "ROOM-C"), STEP, RoomSeedPolicy.of(1234L),
                new FailingProbe(ROOM_B, 2L, cause));

        assertEquals(tickAt(1), coordinator.step());
        assertTrue(coordinator.lastFailure().isEmpty(), "a confirmed tick leaves no diagnosis");

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);

        SiteStepFailure expected = inRoom(tickAt(1), tickAt(2), ROOM_B,
                List.of(ROOM_A), List.of(ROOM_C), "workload feed lost in ROOM-B");
        // The whole contract is in the components: this compares every one of them at once, including
        // the complete ticks, and never looks at any message of the coordination exception.
        assertEquals(expected, thrown.failure());
        assertEquals(expected, coordinator.lastFailure().orElseThrow());
        assertSame(thrown.failure(), coordinator.lastFailure().orElseThrow(),
                "the exception and the coordinator carry the same diagnosis");

        assertSame(cause, thrown.getCause(), "the original exception, wrapped exactly once");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(1), coordinator.lastCompletedTick(), "the confirmed tick is untouched");
    }

    @Test
    void shouldKeepTheDiagnosisThroughFurtherRejectedCalls() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-B");
        CountingProbe probe = new CountingProbe(ROOM_B, 2L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-A", "ROOM-B", "ROOM-C"), STEP, RoomSeedPolicy.of(1234L), probe);

        coordinator.step();
        SiteStepFailure diagnosis = failingStep(coordinator).failure();
        List<String> executions = probe.executions();
        Map<String, Integer> reads = probe.reads();

        for (int i = 0; i < 2; i++) {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, coordinator::step);
            assertNotEquals(DatacenterSiteCoordinationException.class, rejected.getClass(),
                    "a rejection is not an attempt and produces no coordination exception");
            assertSame(diagnosis, coordinator.lastFailure().orElseThrow(), "attempt " + i);
            assertEquals(tickAt(1), coordinator.lastCompletedTick(), "attempt " + i);
            assertEquals(executions, probe.executions(), "attempt " + i);
            assertEquals(reads, probe.reads(), "attempt " + i);
        }
    }

    // 2. The ends of the traversal, and sites of other shapes

    @Test
    void shouldDiagnoseTheFirstRoomFailingOnTheFirstTick() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-A");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-A", "ROOM-B", "ROOM-C"), STEP, RoomSeedPolicy.of(1234L),
                new FailingProbe(ROOM_A, 1L, cause));

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(inRoom(tickAt(0), tickAt(1), ROOM_A,
                List.of(), List.of(ROOM_B, ROOM_C), "workload feed lost in ROOM-A"), failure);
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "the origin survives");
    }

    @Test
    void shouldDiagnoseTheLastDeclaredRoomFailingInANonAlphabeticalSite() {
        RoomCode z = new RoomCode("ROOM-Z");
        RoomCode m = new RoomCode("ROOM-M");
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-A");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-Z", "ROOM-M", "ROOM-A"), STEP, RoomSeedPolicy.of(1234L),
                new FailingProbe(ROOM_A, 1L, cause));

        SiteStepFailure failure = failingStep(coordinator).failure();

        // Declaration order, not alphabetical, and nothing left pending behind the last room.
        assertEquals(inRoom(tickAt(0), tickAt(1), ROOM_A,
                List.of(z, m), List.of(), "workload feed lost in ROOM-A"), failure);
    }

    @Test
    void shouldDiagnoseASingleRoomSiteAndACauseWithoutAMessage() {
        IllegalStateException cause = new IllegalStateException();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-A"), STEP, RoomSeedPolicy.of(1234L), new FailingProbe(ROOM_A, 1L, cause));

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertEquals(inRoom(tickAt(0), tickAt(1), ROOM_A, List.of(), List.of(), null), failure);
        assertEquals(Optional.empty(), failure.causeMessage(),
                "an absent message is absent, not an empty string");
        assertNotEquals(Optional.of(""), failure.causeMessage());
        assertSame(cause, thrown.getCause(), "the diagnosis does not hide the cause");
    }

    // 3. The boundary just past the last room

    @Test
    void shouldDiagnoseAFailureRaisedAfterEveryRoomAdvancedWithoutRunningOffTheRoomLists() {
        // Past the last room the advancing traversal is over and every room counts as completed. A
        // diagnosis that kept slicing the pending ones from the count of completed ones would index
        // one past the end here, and that secondary failure would replace the original cause with an
        // IndexOutOfBoundsException raised inside the diagnosis itself.
        RoomCode z = new RoomCode("ROOM-Z");
        RoomCode m = new RoomCode("ROOM-M");
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-A");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-Z", "ROOM-M", "ROOM-A"), STEP, RoomSeedPolicy.of(1234L),
                failingCaptureOf(ROOM_A, cause));

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertSame(cause, thrown.getCause(),
                "the original cause survives, with no secondary exception on top of it");
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(Optional.of(ROOM_A), failure.room(),
                "the room being captured is identifiable and is named");
        assertEquals(List.of(z, m, ROOM_A), failure.completedRooms(),
                "every room advanced, the one whose capture failed included");
        assertEquals(List.of(), failure.pendingRooms(), "nothing was left pending behind the last room");
        assertEquals(List.of(z, m), failure.capturedRooms(),
                "the two rooms before it were captured; the one that failed was not");
        assertEquals(Optional.of(tickAt(1)), failure.targetTick());
        assertEquals(tickAt(0), failure.lastCompletedTick(), "the origin is untouched");
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(Optional.of("capture refused in ROOM-A"), failure.causeMessage());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
    }

    /**
     * Fails the capture of one room, at the real point where that capture is about to be taken.
     *
     * <p>Every room of the site has advanced by then, which is the boundary under test: the advancing
     * traversal is over and its count has reached the number of declared rooms. The failure is induced
     * <em>just before</em> the capture rather than from inside it, which the phase and the room of the
     * diagnosis describe exactly the same way. It observes two immutable values and holds nothing.
     */
    private static SitePublicationObserver failingCaptureOf(RoomCode room, RuntimeException failure) {
        return new SitePublicationObserver() {

            @Override
            public void beforeCapture(RoomCode capturing, SimulationTick tick) {
                if (capturing.equals(room)) throw failure;
            }
        };
    }

    // 4. No diagnosis while things go well, and isolation

    @Test
    void shouldKeepNoDiagnosisWhileTheSiteSucceedsAndLeaveHealthySitesAlone() {
        DatacenterSiteDefinition site = site("ROOM-A", "ROOM-B", "ROOM-C");
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        DatacenterSiteCoordinator healthy = new DatacenterSiteCoordinator(site, STEP, policy);
        assertEquals(DatacenterSiteCoordinator.State.READY, healthy.state());
        assertTrue(healthy.lastFailure().isEmpty(), "READY carries no diagnosis");
        for (long index = 1; index <= 3; index++) {
            assertEquals(tickAt(index), healthy.step());
            assertTrue(healthy.lastFailure().isEmpty(), "ACTIVE carries no diagnosis, tick " + index);
        }

        DatacenterSiteCoordinator broken = new DatacenterSiteCoordinator(site, STEP, policy,
                new FailingProbe(ROOM_B, 1L, new IllegalStateException("workload feed lost in ROOM-B")));
        assertTrue(failingStep(broken).failure().room().isPresent());

        assertTrue(healthy.lastFailure().isEmpty(), "the healthy site is untouched");
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, healthy.state());
        assertEquals(tickAt(4), healthy.step());
    }

    // 4. The diagnosis is immutable and is read by field

    @Test
    void shouldCopyTheRoomListsDefensivelyAndReturnThemUnmodifiable() {
        List<RoomCode> completed = new ArrayList<>(List.of(ROOM_A));
        List<RoomCode> pending = new ArrayList<>(List.of(ROOM_C));
        SiteStepFailure failure = new SiteStepFailure(SiteStepFailurePhase.ROOM_EXECUTION, tickAt(1),
                Optional.of(tickAt(2)), Optional.of(ROOM_B), completed, pending,
                Optional.empty(), Optional.empty(), IllegalStateException.class, Optional.of("lost"));

        completed.add(ROOM_C);
        pending.clear();

        assertEquals(List.of(ROOM_A), failure.completedRooms(), "later changes to the input do not reach it");
        assertEquals(List.of(ROOM_C), failure.pendingRooms());
        assertThrows(UnsupportedOperationException.class, () -> failure.completedRooms().add(ROOM_B));
        assertThrows(UnsupportedOperationException.class, () -> failure.pendingRooms().clear());
    }

    @Test
    void shouldExposeEveryComponentWithoutParsingAnyMessage() {
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-B");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("ROOM-A", "ROOM-B", "ROOM-C"), STEP, RoomSeedPolicy.of(1234L),
                new FailingProbe(ROOM_B, 1L, cause));

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, failure.phase());
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertEquals(Optional.of(tickAt(1)), failure.targetTick());
        assertEquals(Optional.of(ROOM_B), failure.room());
        assertEquals(List.of(ROOM_A), failure.completedRooms());
        assertEquals(List.of(ROOM_C), failure.pendingRooms());
        assertEquals(List.of(), failure.capturedRooms(),
                "ROOM-A advanced, but capturing only starts once every room has");
        assertEquals(Optional.empty(), failure.expectedTick(), "no temporal disagreement was involved");
        assertEquals(Optional.empty(), failure.observedTick());
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(Optional.of("workload feed lost in ROOM-B"), failure.causeMessage());

        // The message is a rendering of those components, never the contract.
        assertEquals(failure.describe(), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("ROOM-B"), thrown.getMessage());
    }

    @Test
    void shouldRejectNullComponentsAndNullExceptionArguments() {
        SiteStepFailure failure = inRoom(tickAt(0), tickAt(1), ROOM_A, List.of(), List.of(), "lost");
        assertThrows(NullPointerException.class, () -> new SiteStepFailure(null, tickAt(0),
                Optional.empty(), Optional.empty(), List.of(), List.of(), Optional.empty(),
                Optional.empty(), IllegalStateException.class, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteStepFailure(
                SiteStepFailurePhase.ROOM_EXECUTION, tickAt(0), Optional.empty(), Optional.empty(),
                List.of(), List.of(), Optional.empty(), Optional.empty(), null, Optional.empty()));
        assertThrows(NullPointerException.class,
                () -> new DatacenterSiteCoordinationException(null, new IllegalStateException()));
        assertThrows(NullPointerException.class,
                () -> new DatacenterSiteCoordinationException(failure, null));
    }

    /** A probe that also counts, to prove a rejected call reads nothing. */
    private static final class CountingProbe implements WorkloadReadObserver {

        private final List<String> executions = new ArrayList<>();
        private final Map<String, Integer> reads = new java.util.LinkedHashMap<>();
        private final RoomCode failingRoom;
        private final long failingTick;
        private final RuntimeException failure;

        CountingProbe(RoomCode failingRoom, long failingTick, RuntimeException failure) {
            this.failingRoom = failingRoom;
            this.failingTick = failingTick;
            this.failure = failure;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            String key = room.value() + "@" + tick.index();
            if (reads.merge(key, 1, Integer::sum) == 1) executions.add(key);
            if (room.equals(failingRoom) && tick.index() == failingTick) throw failure;
        }

        List<String> executions() {
            return List.copyOf(executions);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }
}

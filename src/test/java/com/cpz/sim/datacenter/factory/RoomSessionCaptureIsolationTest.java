package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * Capturing one room of a site never reaches, perturbs or borrows from another.
 *
 * <p>The scenario is the checked-in two-room site, whose rooms deliberately repeat rack locations,
 * columns and hot-aisle codes: twenty-four rack locations and the codes {@code HA01}..{@code HA03}
 * exist in both. Repetition is what makes a leak visible, because a snapshot that came from the wrong
 * room would still look structurally plausible.
 *
 * <p>Besides isolation, the class checks that capturing is free of consequences for the run: a site
 * captured after every advance must read exactly the same inputs, stand on the same clocks and reach
 * the same state as one that is never captured, and rebuilding from the same definition and seeds must
 * reproduce the same captures.
 *
 * @author CPZ
 */
class RoomSessionCaptureIsolationTest {

    private static final Path SITE = Path.of("data", "config", "datacenter-multiroom.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 20261217L;

    /** Counts the effective workload reads of every room, which is what a capture must not add to. */
    private static final class ReadCounter implements WorkloadReadObserver {
        private final Map<RoomCode, AtomicInteger> readsByRoom = new LinkedHashMap<>();

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            readsByRoom.computeIfAbsent(room, ignored -> new AtomicInteger()).incrementAndGet();
        }

        Map<RoomCode, Integer> snapshot() {
            Map<RoomCode, Integer> counts = new LinkedHashMap<>();
            readsByRoom.forEach((room, reads) -> counts.put(room, reads.get()));
            return counts;
        }
    }

    private static DatacenterSiteDefinition site() {
        return new JsonDatacenterConfigLoader().loadSite(SITE);
    }

    private static Map<RoomCode, RoomSimulationSession> sessions() {
        return new DatacenterSiteSessionFactory().create(site(), STEP, RoomSeedPolicy.of(SEED));
    }

    private static Map<RoomCode, RoomSimulationSession> sessions(WorkloadReadObserver observer) {
        return new DatacenterSiteSessionFactory(observer).create(site(), STEP, RoomSeedPolicy.of(SEED));
    }

    @Test
    void shouldConfirmTheScenarioRepeatsLocationsAndAisleCodesBetweenRooms() {
        Map<RoomCode, RoomSimulationSession> rooms = sessions();

        Set<RackLocation> first = rackLocationsOf(rooms.get(ROOM_01));
        Set<RackLocation> second = rackLocationsOf(rooms.get(ROOM_02));

        assertFalse(first.isEmpty());
        assertFalse(second.isEmpty());
        assertFalse(intersection(first, second).isEmpty(),
                "the scenario must repeat rack locations between rooms for this test to mean anything");
        assertNotEquals(first, second, "the rooms must not be identical either");
    }

    @Test
    void shouldCaptureEachRoomFromItsOwnStateWhenLocationsRepeat() {
        Map<RoomCode, RoomSimulationSession> rooms = sessions();
        RoomSimulationSession first = rooms.get(ROOM_01);
        RoomSimulationSession second = rooms.get(ROOM_02);

        // Distinguishable states: one room is two ticks ahead of the other.
        first.step();
        first.step();
        second.step();

        DatacenterSimulationStepSnapshot firstStep = first.captureCurrentStep();
        DatacenterSimulationStepSnapshot secondStep = second.captureCurrentStep();

        assertEquals(2L, firstStep.tickIndex());
        assertEquals(1L, secondStep.tickIndex());
        assertEquals(60.0, firstStep.elapsedSeconds());
        assertEquals(30.0, secondStep.elapsedSeconds());

        // Each capture describes its own room: the racks it holds are that room's racks.
        assertEquals(rackLocationsOf(first), firstStep.operationalSnapshot().racks().keySet());
        assertEquals(rackLocationsOf(second), secondStep.operationalSnapshot().racks().keySet());
        assertNotEquals(firstStep.operationalSnapshot().racks().size(),
                secondStep.operationalSnapshot().racks().size());

        // A location both rooms declare must carry each room's own numbers, not one shared value.
        RackLocation shared = intersection(rackLocationsOf(first), rackLocationsOf(second)).iterator().next();
        RackOperationalSnapshot fromFirst = firstStep.operationalSnapshot().racks().get(shared);
        RackOperationalSnapshot fromSecond = secondStep.operationalSnapshot().racks().get(shared);
        assertNotSame(fromFirst, fromSecond);
        assertEquals(shared, fromFirst.location());
        assertEquals(shared, fromSecond.location());
        assertNotEquals(fromFirst.averageOnlineTemperatureCelsius(),
                fromSecond.averageOnlineTemperatureCelsius(),
                "two rooms at different ticks must not report the same temperature for a repeated rack");
    }

    @Test
    void shouldInterleaveAdvancesAndCapturesWithoutCrossingRooms() {
        Map<RoomCode, RoomSimulationSession> rooms = sessions();
        RoomSimulationSession first = rooms.get(ROOM_01);
        RoomSimulationSession second = rooms.get(ROOM_02);
        List<Long> firstIndices = new ArrayList<>();
        List<Long> secondIndices = new ArrayList<>();

        for (int round = 1; round <= 3; round++) {
            first.step();
            // Capturing the first room leaves the second exactly where it was.
            SimulationTick secondClockBefore = second.currentTick();
            firstIndices.add(first.captureCurrentStep().tickIndex());
            firstIndices.add(first.captureCurrentStep().tickIndex());
            assertEquals(secondClockBefore, second.currentTick());

            second.step();
            SimulationTick firstClockBefore = first.currentTick();
            secondIndices.add(second.captureCurrentStep().tickIndex());
            assertEquals(firstClockBefore, first.currentTick());
        }

        assertEquals(List.of(1L, 1L, 2L, 2L, 3L, 3L), firstIndices);
        assertEquals(List.of(1L, 2L, 3L), secondIndices);
    }

    @Test
    void shouldLeaveTheRunIdenticalWhetherOrNotItIsCaptured() {
        ReadCounter capturedReads = new ReadCounter();
        ReadCounter untouchedReads = new ReadCounter();
        Map<RoomCode, RoomSimulationSession> captured = sessions(capturedReads);
        Map<RoomCode, RoomSimulationSession> untouched = sessions(untouchedReads);

        List<DatacenterSimulationStepSnapshot> alongTheWay = new ArrayList<>();
        for (int tick = 0; tick < 3; tick++) {
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                captured.get(room).step();
                // Two captures per advance, so any per-capture side effect would show up twice over.
                alongTheWay.add(captured.get(room).captureCurrentStep());
                alongTheWay.add(captured.get(room).captureCurrentStep());
                untouched.get(room).step();
            }
        }

        assertEquals(untouchedReads.snapshot(), capturedReads.snapshot(),
                "capturing must consume no input sample");
        assertFalse(capturedReads.snapshot().isEmpty());
        for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
            assertEquals(untouched.get(room).currentTick(), captured.get(room).currentTick(), room.value());
            // The run that was captured all along ends in exactly the state of the one that never was.
            assertEquals(StepSnapshotDump.of(untouched.get(room).captureCurrentStep()),
                    StepSnapshotDump.of(captured.get(room).captureCurrentStep()), room.value());
        }
        assertEquals(12, alongTheWay.size());
    }

    @Test
    void shouldReproduceEveryCaptureWhenSessionsAreRebuiltFromTheSameDefinitionAndSeeds() {
        List<DatacenterSimulationStepSnapshot> retained = new ArrayList<>();
        Map<RoomCode, RoomSimulationSession> firstRun = sessions();
        for (int tick = 0; tick < 3; tick++)
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                firstRun.get(room).step();
                retained.add(firstRun.get(room).captureCurrentStep());
            }
        List<String> whenCaptured = retained.stream().map(StepSnapshotDump::of).toList();

        // A rebuild is a reconstruction: new models, engines, systems and sources from the same basis.
        Map<RoomCode, RoomSimulationSession> secondRun = sessions();
        assertNotSame(firstRun.get(ROOM_01), secondRun.get(ROOM_01));
        assertNotSame(firstRun.get(ROOM_01).datacenter(), secondRun.get(ROOM_01).datacenter());
        List<DatacenterSimulationStepSnapshot> replayed = new ArrayList<>();
        for (int tick = 0; tick < 3; tick++)
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                secondRun.get(room).step();
                replayed.add(secondRun.get(room).captureCurrentStep());
            }

        assertEquals(retained.size(), replayed.size());
        for (int index = 0; index < retained.size(); index++) {
            assertNotSame(retained.get(index), replayed.get(index));
            assertEquals(StepSnapshotDump.of(replayed.get(index)), whenCaptured.get(index),
                    "capture " + index + " must be reproducible from the same definition and seeds");
        }
        // The retained snapshots are still the ones that were handed out, untouched by the second run.
        assertEquals(whenCaptured, retained.stream().map(StepSnapshotDump::of).toList());
    }

    @Test
    void shouldKeepGroupsAndRacksLocalToTheirOwnRoom() {
        Map<RoomCode, RoomSimulationSession> rooms = sessions();
        DatacenterSiteDefinition site = site();

        for (RoomCode code : List.of(ROOM_01, ROOM_02)) {
            RoomSimulationSession session = rooms.get(code);
            session.step();
            DatacenterSimulationStepSnapshot step = session.captureCurrentStep();

            Set<String> declared = site.findRoom(code).orElseThrow().definition().layout().hotAisles()
                    .stream().map(aisle -> aisle.code()).collect(Collectors.toUnmodifiableSet());
            assertEquals(declared, step.operationalSnapshot().serverGroups().keySet(), code.value());
            assertEquals(rackLocationsOf(session), step.operationalSnapshot().racks().keySet(), code.value());
            assertEquals(session.datacenter().getServers().size(),
                    step.energySnapshot().servers().size(), code.value());
        }

        // The two rooms share aisle codes, so the groups are only distinguishable by their contents.
        DatacenterSimulationStepSnapshot first = rooms.get(ROOM_01).captureCurrentStep();
        DatacenterSimulationStepSnapshot second = rooms.get(ROOM_02).captureCurrentStep();
        Set<String> sharedCodes = intersection(first.operationalSnapshot().serverGroups().keySet(),
                second.operationalSnapshot().serverGroups().keySet());
        assertFalse(sharedCodes.isEmpty(), "the scenario must repeat hot-aisle codes between rooms");
        for (String code : sharedCodes)
            assertNotEquals(first.operationalSnapshot().serverGroups().get(code),
                    second.operationalSnapshot().serverGroups().get(code),
                    "aisle " + code + " must describe its own room");
    }

    /** Every rack the model declares, which is what the operational snapshot aggregates by. */
    private static Set<RackLocation> rackLocationsOf(RoomSimulationSession session) {
        return session.datacenter().getRacks().stream()
                .map(Rack::getLocation)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static <T> Set<T> intersection(Set<T> first, Set<T> second) {
        return first.stream().filter(second::contains).collect(Collectors.toUnmodifiableSet());
    }
}

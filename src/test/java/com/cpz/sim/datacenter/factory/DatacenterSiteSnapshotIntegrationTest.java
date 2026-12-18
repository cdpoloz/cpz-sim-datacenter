package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RackLocation;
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
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DatacenterSiteSnapshot} over the checked-in two-room site, with real sessions.
 *
 * <p>The rooms of that site deliberately repeat rack locations, columns and hot-aisle codes, so a
 * snapshot that took a capture from the wrong room would still look structurally plausible. Every room
 * is advanced before any of them is captured, which is the order a coordinator will follow, and the
 * tick is the one a fixed-step site clock started at zero would have reached.
 *
 * @author CPZ
 */
class DatacenterSiteSnapshotIntegrationTest {

    private static final Path SITE = Path.of("data", "config", "datacenter-multiroom.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode UNDECLARED = new RoomCode("ROOM-99");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 20261217L;

    private static DatacenterSiteDefinition site() {
        return new JsonDatacenterConfigLoader().loadSite(SITE);
    }

    private static Map<RoomCode, RoomSimulationSession> sessions(DatacenterSiteDefinition site) {
        return new DatacenterSiteSessionFactory().create(site, STEP, RoomSeedPolicy.of(SEED));
    }

    /** The tick a fixed-step site clock started at zero stands on after {@code index} advances. */
    private static SimulationTick siteTick(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** Advances every room once, then captures every room, which is the order a coordinator uses. */
    private static DatacenterSiteSnapshot advanceAndCapture(DatacenterSiteDefinition site,
            Map<RoomCode, RoomSimulationSession> sessions, long index) {
        sessions.values().forEach(RoomSimulationSession::step);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        sessions.forEach((code, session) -> captures.put(code, session.captureCurrentStep()));
        return DatacenterSiteSnapshot.of(site, siteTick(index), captures);
    }

    @Test
    void shouldHoldTheCompleteDetailOfEveryRoomForOneCommonStep() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);

        sessions.values().forEach(RoomSimulationSession::step);
        DatacenterSimulationStepSnapshot first = sessions.get(ROOM_01).captureCurrentStep();
        DatacenterSimulationStepSnapshot second = sessions.get(ROOM_02).captureCurrentStep();
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site, siteTick(1),
                new LinkedHashMap<>(Map.of(ROOM_01, first, ROOM_02, second)));

        assertEquals(1L, snapshot.tick().index());
        assertEquals(STEP, snapshot.tick().elapsedTime());
        assertEquals(STEP, snapshot.tick().deltaTime());
        assertEquals(List.of(ROOM_01, ROOM_02), List.copyOf(snapshot.rooms().keySet()));
        assertSame(first, snapshot.findRoom(ROOM_01).orElseThrow());
        assertSame(second, snapshot.findRoom(ROOM_02).orElseThrow());
        assertEquals(Optional.empty(), snapshot.findRoom(UNDECLARED));

        // The detail of each room is exactly that room's own capture, field by field.
        assertEquals(StepSnapshotDump.of(first), StepSnapshotDump.of(snapshot.rooms().get(ROOM_01)));
        assertEquals(StepSnapshotDump.of(second), StepSnapshotDump.of(snapshot.rooms().get(ROOM_02)));
        // The coupled route of this scenario is carried whole.
        for (DatacenterSimulationStepSnapshot step : snapshot.rooms().values()) {
            assertTrue(step.hasCoolingSnapshot());
            assertTrue(step.hasRackCoolingSnapshot());
            assertTrue(step.facilityEnergySnapshot().isPresent());
            assertTrue(step.operationalSnapshot().roomAirSnapshot().isPresent());
        }
    }

    @Test
    void shouldKeepEachRoomSeparateWhenLocationsAndAisleCodesRepeat() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions, 1);

        Set<RackLocation> first = rackLocationsOf(sessions.get(ROOM_01));
        Set<RackLocation> second = rackLocationsOf(sessions.get(ROOM_02));
        Set<RackLocation> shared = first.stream().filter(second::contains)
                .collect(Collectors.toUnmodifiableSet());
        assertFalse(shared.isEmpty(), "the scenario must repeat rack locations between rooms");

        assertEquals(first, snapshot.rooms().get(ROOM_01).operationalSnapshot().racks().keySet());
        assertEquals(second, snapshot.rooms().get(ROOM_02).operationalSnapshot().racks().keySet());
        assertNotEquals(snapshot.rooms().get(ROOM_01).operationalSnapshot().racks().size(),
                snapshot.rooms().get(ROOM_02).operationalSnapshot().racks().size());

        // A repeated location carries each room's own numbers, and the rooms are distinguishable.
        RackLocation location = shared.iterator().next();
        RackOperationalSnapshot fromFirst =
                snapshot.rooms().get(ROOM_01).operationalSnapshot().racks().get(location);
        RackOperationalSnapshot fromSecond =
                snapshot.rooms().get(ROOM_02).operationalSnapshot().racks().get(location);
        assertEquals(location, fromFirst.location());
        assertEquals(location, fromSecond.location());
        assertNotSame(fromFirst, fromSecond);

        // Hot-aisle codes repeat too, so the groups are only told apart by their contents.
        Set<String> sharedAisles = snapshot.rooms().get(ROOM_01).operationalSnapshot().serverGroups()
                .keySet().stream()
                .filter(snapshot.rooms().get(ROOM_02).operationalSnapshot().serverGroups()::containsKey)
                .collect(Collectors.toUnmodifiableSet());
        assertFalse(sharedAisles.isEmpty(), "the scenario must repeat hot-aisle codes between rooms");
        for (String aisle : sharedAisles)
            assertNotEquals(snapshot.rooms().get(ROOM_01).operationalSnapshot().serverGroups().get(aisle),
                    snapshot.rooms().get(ROOM_02).operationalSnapshot().serverGroups().get(aisle));
    }

    @Test
    void shouldKeepARetainedSiteSnapshotWhileTheSimulationKeepsRunning() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        DatacenterSiteSnapshot retained = advanceAndCapture(site, sessions, 1);
        String whenTaken = dump(retained);

        DatacenterSiteSnapshot later = null;
        for (long index = 2; index <= 4; index++) later = advanceAndCapture(site, sessions, index);

        assertEquals(whenTaken, dump(retained));
        assertEquals(1L, retained.tick().index());
        assertEquals(4L, later.tick().index());
        assertNotEquals(whenTaken, dump(later));
        // And still after the rooms have moved on three more ticks.
        assertEquals(whenTaken, dump(retained));
    }

    @Test
    void shouldReproduceASiteSnapshotWhenSessionsAreRebuiltWithTheSameSeeds() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> firstRun = sessions(site);
        List<String> dumps = new ArrayList<>();
        List<DatacenterSiteSnapshot> retained = new ArrayList<>();
        for (long index = 1; index <= 3; index++) {
            DatacenterSiteSnapshot snapshot = advanceAndCapture(site, firstRun, index);
            retained.add(snapshot);
            dumps.add(dump(snapshot));
        }

        // A rebuild is a reconstruction: new models, engines, systems and sources from the same basis.
        Map<RoomCode, RoomSimulationSession> secondRun = sessions(site);
        assertNotSame(firstRun.get(ROOM_01), secondRun.get(ROOM_01));
        assertNotSame(firstRun.get(ROOM_01).datacenter(), secondRun.get(ROOM_01).datacenter());
        for (int index = 0; index < dumps.size(); index++) {
            DatacenterSiteSnapshot replayed = advanceAndCapture(site, secondRun, index + 1L);
            assertNotSame(retained.get(index), replayed);
            assertEquals(dumps.get(index), dump(replayed),
                    "site snapshot " + (index + 1) + " must be reproducible from the same seeds");
        }
        // The retained ones are still what they were when they were taken.
        assertEquals(dumps, retained.stream().map(DatacenterSiteSnapshotIntegrationTest::dump).toList());
    }

    @Test
    void shouldIgnoreLaterChangesToTheCaptureMapAndRefuseChangesToItsOwn() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        sessions.values().forEach(RoomSimulationSession::step);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        sessions.forEach((code, session) -> captures.put(code, session.captureCurrentStep()));
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site, siteTick(1), captures);
        String whenTaken = dump(snapshot);

        captures.clear();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.rooms().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.rooms().remove(ROOM_01));
        DatacenterSimulationStepSnapshot step = snapshot.rooms().get(ROOM_01);
        assertThrows(UnsupportedOperationException.class,
                () -> step.operationalSnapshot().racks().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.operationalSnapshot().serverGroups().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.energySnapshot().servers().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.healthSnapshot().servers().getFirst().alertReasons().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.coolingSnapshot().orElseThrow().units().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.rackCoolingSnapshot().orElseThrow().units().clear());

        assertEquals(whenTaken, dump(snapshot));
        assertEquals(2, snapshot.rooms().size());
    }

    @Test
    void shouldRejectRealCapturesThatDoNotShareTheCommonTick() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        sessions.values().forEach(RoomSimulationSession::step);
        DatacenterSimulationStepSnapshot firstTick = sessions.get(ROOM_02).captureCurrentStep();
        // Only one room advances again, so the two captures no longer belong to the same step.
        sessions.get(ROOM_01).step();
        Map<RoomCode, DatacenterSimulationStepSnapshot> mixed = new LinkedHashMap<>();
        mixed.put(ROOM_01, sessions.get(ROOM_01).captureCurrentStep());
        mixed.put(ROOM_02, firstTick);

        assertEquals("room 'ROOM-02' captured a different tick: expected index 2, found 1",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site, siteTick(2), mixed)).getMessage());
    }

    @Test
    void shouldNotDetectCapturesSwappedBetweenTwoDeclaredRooms() {
        // This pins the documented limit of the contract rather than a desirable behaviour: a room's
        // capture carries no room code, so two captures of the same tick exchanged between two
        // declared keys cannot be told apart here. Pairing each capture with the session it came from
        // is the duty of whoever builds the map.
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        sessions.values().forEach(RoomSimulationSession::step);
        DatacenterSimulationStepSnapshot first = sessions.get(ROOM_01).captureCurrentStep();
        DatacenterSimulationStepSnapshot second = sessions.get(ROOM_02).captureCurrentStep();
        Map<RoomCode, DatacenterSimulationStepSnapshot> swapped = new LinkedHashMap<>();
        swapped.put(ROOM_01, second);
        swapped.put(ROOM_02, first);

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site, siteTick(1), swapped);

        assertSame(second, snapshot.rooms().get(ROOM_01));
        assertSame(first, snapshot.rooms().get(ROOM_02));
    }

    /** Dumps the tick and every room of a site snapshot, in order and field by field. */
    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        builder.append(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                builder.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        return builder.toString();
    }

    private static Set<RackLocation> rackLocationsOf(RoomSimulationSession session) {
        return session.datacenter().getRacks().stream()
                .map(Rack::getLocation)
                .collect(Collectors.toUnmodifiableSet());
    }
}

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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one advance publishes: the pair of confirmed tick and site snapshot, and when it becomes visible.
 *
 * <p>Three things are pinned here. That a site publishes <b>nothing</b> until a tick completes, and
 * nothing again after a rebuild. That a confirmed tick always arrives together with the snapshot of
 * that very tick, whole, ordered and aggregated. And that reading is free of consequences: the same
 * instance comes back however often it is asked for, no room runs, no sample is read, and a reader
 * caught in the middle of an advance sees the previous publication, never a half-built one.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorPublicationTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");

    // Probes: they watch the reads by value; they never supply, replace or alter a source.

    /** Counts the per-room-and-tick reads, and can fail one room at one tick with a prepared instance. */
    private static final class SiteProbe implements WorkloadReadObserver {

        private final Map<String, Integer> reads = new LinkedHashMap<>();
        private final RoomCode failingRoom;
        private final long failingTick;
        private final RuntimeException failure;

        SiteProbe() {
            this(null, 0L, null);
        }

        SiteProbe(RoomCode failingRoom, long failingTick, RuntimeException failure) {
            this.failingRoom = failingRoom;
            this.failingTick = failingTick;
            this.failure = failure;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(room.value() + "@" + tick.index(), 1, Integer::sum);
            if (room.equals(failingRoom) && tick.index() == failingTick) throw failure;
        }

        /** A snapshot of the counts, which a later comparison cannot falsify. */
        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    /** A composition-ready room that repeats every local location, told apart only by its code. */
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

    private static DatacenterSiteDefinition site(String... roomCodes) {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : roomCodes) rooms.add(new RoomScopedDatacenterDefinition(utilization(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** Dumps a site snapshot field by field: its tick, every room in order and the three aggregates. */
    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        builder.append(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                builder.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        // The three aggregates are package-private records, which the reflective dump of another
        // package cannot read; their own toString prints every component, doubles round-tripped.
        builder.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        builder.append("servers=").append(snapshot.operational().servers()).append('\n');
        builder.append("cooling=").append(snapshot.operational().cooling()).append('\n');
        return builder.toString();
    }

    /**
     * Asserts the published pair of a confirmed tick: the same tick on both halves, every declared room
     * in declaration order, each capture on that tick, and the aggregate there to be read.
     */
    private static DatacenterSiteSnapshot assertPublished(DatacenterSiteCoordinator coordinator, long index) {
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
        assertEquals(tickAt(index), snapshot.tick(), "tick " + index);
        assertSame(coordinator.lastCompletedTick(), snapshot.tick(),
                "the published tick and the tick of the published snapshot are one value");
        assertEquals(coordinator.roomCodes(), List.copyOf(snapshot.rooms().keySet()),
                "every declared room, in declaration order");
        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : snapshot.rooms().entrySet()) {
            assertEquals(index, entry.getValue().tickIndex(), entry.getKey().value());
            assertEquals(tickAt(index).elapsedSeconds(), entry.getValue().elapsedSeconds(), 0.0,
                    entry.getKey().value());
        }
        assertTrue(snapshot.operational().servers().installedServerCount() > 0L,
                "the aggregate of the site is there to be read");
        return snapshot;
    }

    // 1. The origin publishes nothing, however often it is asked

    @Test
    void shouldPublishNoSnapshotAtTheOriginHoweverOftenItIsQueried() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L), probe);

        for (int i = 0; i < 4; i++) {
            assertEquals(Optional.empty(), coordinator.lastSnapshot(), "query " + i);
            assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(), "query " + i);
            assertEquals(tickAt(0), coordinator.lastCompletedTick(), "query " + i);
        }
        assertEquals(Map.of(), probe.reads(), "asking the origin reads nothing");
    }

    // 2. Every confirmed tick publishes its own snapshot, whole

    @Test
    void shouldPublishTheSnapshotOfTheFirstTickAndOfEveryTickAfterIt() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(20261217L));
        assertEquals(Optional.empty(), coordinator.lastSnapshot());

        for (long index = 1; index <= 3; index++) {
            assertEquals(tickAt(index), coordinator.step());
            DatacenterSiteSnapshot snapshot = assertPublished(coordinator, index);
            assertEquals(List.of(new RoomCode("ROOM-01"), new RoomCode("ROOM-02")),
                    List.copyOf(snapshot.rooms().keySet()));
            // The elapsed time of the site and of every room agree on the same instant.
            assertEquals(STEP.multipliedBy(index), snapshot.tick().elapsedTime());
            assertEquals(STEP, snapshot.tick().deltaTime(), "the delta stays the common step");
        }
    }

    @Test
    void shouldPublishAnOrderedUnmodifiableMapAndAnAggregateOfTheWholeSite() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-C", "ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        coordinator.step();

        DatacenterSiteSnapshot snapshot = assertPublished(coordinator, 1L);
        assertEquals(List.of(ROOM_C, ROOM_A, ROOM_B), List.copyOf(snapshot.rooms().keySet()),
                "declaration order, not alphabetical");
        assertThrows(UnsupportedOperationException.class, () -> snapshot.rooms().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.rooms().remove(ROOM_A));
        assertEquals(Optional.empty(), snapshot.findRoom(new RoomCode("ROOM-99")));
        assertSame(snapshot.rooms().get(ROOM_A), snapshot.findRoom(ROOM_A).orElseThrow());

        // Each room is accounted for exactly once by the servers of the site.
        long perRoom = base().servers().size();
        assertEquals(3 * perRoom, snapshot.operational().servers().installedServerCount());
        assertTrue(snapshot.operational().electrical().totalFacilityPowerWatts() > 0.0);
        assertTrue(snapshot.operational().cooling().usedCoolingCapacityWatts().isPresent(),
                "this scenario declares cooling capacity");
    }

    @Test
    void shouldHandBackTheSameRetainedSnapshotUntilTheNextTickReplacesIt() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        coordinator.step();

        DatacenterSiteSnapshot first = coordinator.lastSnapshot().orElseThrow();
        for (int i = 0; i < 4; i++)
            assertSame(first, coordinator.lastSnapshot().orElseThrow(),
                    "query " + i + " must hand back the retained value, not a rebuilt one");
        String whenTaken = dump(first);

        coordinator.step();

        DatacenterSiteSnapshot second = coordinator.lastSnapshot().orElseThrow();
        assertNotSame(first, second, "the second tick publishes its own snapshot");
        assertEquals(2L, second.tick().index());
        // What the caller kept goes on describing the step it was taken from.
        assertEquals(1L, first.tick().index());
        assertEquals(whenTaken, dump(first));
    }

    // 3. A reader caught inside an advance sees the previous publication

    @Test
    void shouldShowThePreviousPublicationWhileAnAdvanceIsStillRunning() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<DatacenterSiteCoordinator.State> statesSeen = new ArrayList<>();
        List<SimulationTick> ticksSeen = new ArrayList<>();
        List<Optional<DatacenterSiteSnapshot>> snapshotsSeen = new ArrayList<>();
        WorkloadReadObserver reader = (room, tick) -> {
            DatacenterSiteCoordinator site = holder.get();
            statesSeen.add(site.state());
            ticksSeen.add(site.lastCompletedTick());
            snapshotsSeen.add(site.lastSnapshot());
        };
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L), reader);
        holder.set(coordinator);

        coordinator.step();

        // The first advance: nothing had been published, so nothing is observed mid-flight either.
        assertTrue(ticksSeen.stream().allMatch(seen -> seen.equals(tickAt(0))),
                "the origin is what a reader sees during the first advance");
        assertTrue(snapshotsSeen.stream().allMatch(Optional::isEmpty),
                "no half-built snapshot is visible while the first tick is being prepared");
        assertTrue(statesSeen.stream().allMatch(seen -> seen == DatacenterSiteCoordinator.State.READY),
                "the state moves to ACTIVE with the publication, not before it");
        DatacenterSiteSnapshot afterFirst = assertPublished(coordinator, 1L);

        statesSeen.clear();
        ticksSeen.clear();
        snapshotsSeen.clear();
        coordinator.step();

        // The second advance: every read sees the pair the first advance published, undisturbed.
        assertTrue(ticksSeen.stream().allMatch(seen -> seen.equals(tickAt(1))), "tick 1 stays published");
        for (Optional<DatacenterSiteSnapshot> seen : snapshotsSeen)
            assertSame(afterFirst, seen.orElseThrow(), "the previous snapshot, same instance");
        assertTrue(statesSeen.stream().allMatch(seen -> seen == DatacenterSiteCoordinator.State.ACTIVE));
        assertNotSame(afterFirst, assertPublished(coordinator, 2L));
    }

    // 4. Reading is free of consequences

    @Test
    void shouldNeitherReadASampleNorAdvanceAnythingWhileTheSiteIsQueried() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L), probe);
        coordinator.step();
        Map<String, Integer> afterFirstTick = probe.reads();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        for (int i = 0; i < 5; i++) {
            assertSame(published, coordinator.lastSnapshot().orElseThrow(), "query " + i);
            coordinator.lastCompletedTick();
            coordinator.roomCodes();
            coordinator.state();
            assertEquals(afterFirstTick, probe.reads(), "query " + i + " consumed a sample");
        }
        assertEquals(whenTaken, dump(published), "querying did not recapture or re-aggregate anything");
        assertEquals(tickAt(1), coordinator.lastCompletedTick(), "querying did not move the site");

        // And the advance that follows is the one it would have been.
        assertEquals(tickAt(2), coordinator.step());
        assertEquals(base().servers().size(), probe.reads().get("ROOM-A@2"),
                "ROOM-A ran the second tick exactly once, with one sample per server");
        assertPublished(coordinator, 2L);
    }

    // 5. A rebuild takes the publication back to the origin

    @Test
    void shouldPublishNothingAgainAfterARestartFromReadyActiveAndFailed() {
        // From READY, where nothing had been published.
        DatacenterSiteCoordinator fromReady =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        fromReady.restart();
        assertEquals(Optional.empty(), fromReady.lastSnapshot());
        assertEquals(DatacenterSiteCoordinator.State.READY, fromReady.state());

        // From ACTIVE, where a snapshot was published and must be dropped.
        DatacenterSiteCoordinator fromActive =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        fromActive.step();
        DatacenterSiteSnapshot kept = fromActive.lastSnapshot().orElseThrow();
        String whenTaken = dump(kept);
        fromActive.restart();
        assertEquals(Optional.empty(), fromActive.lastSnapshot(), "a rebuilt site has published nothing");
        assertEquals(tickAt(0), fromActive.lastCompletedTick());
        assertTrue(fromActive.lastFailure().isEmpty(), "and carries no diagnosis");
        assertTrue(fromActive.lastRestartFailure().isEmpty());
        assertEquals(whenTaken, dump(kept), "what the caller kept is untouched by the rebuild");

        // From FAILED, where the retained publication of tick 1 survived the failure of tick 2.
        IllegalStateException cause = new IllegalStateException("workload feed lost in ROOM-B");
        DatacenterSiteCoordinator fromFailed = new DatacenterSiteCoordinator(
                site("ROOM-A", "ROOM-B", "ROOM-C"), STEP, RoomSeedPolicy.of(1234L),
                new SiteProbe(ROOM_B, 2L, cause));
        fromFailed.step();
        DatacenterSiteSnapshot retained = fromFailed.lastSnapshot().orElseThrow();
        assertThrows(DatacenterSiteCoordinationException.class, fromFailed::step);
        assertEquals(DatacenterSiteCoordinator.State.FAILED, fromFailed.state());
        assertSame(retained, fromFailed.lastSnapshot().orElseThrow(), "a failure publishes nothing");
        fromFailed.restart();
        assertEquals(Optional.empty(), fromFailed.lastSnapshot());
        assertTrue(fromFailed.lastFailure().isEmpty(), "the rebuild cleared the advance diagnosis");
        assertTrue(fromFailed.lastRestartFailure().isEmpty());
    }

    @Test
    void shouldKeepPublishingNothingThroughConsecutiveRestartsAndRepeatTheFirstTickAfterwards() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        for (long index = 1; index <= 2; index++) coordinator.step();
        String beforeRestart = dump(coordinator.lastSnapshot().orElseThrow());

        coordinator.restart();
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
        coordinator.restart();
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "a second rebuild publishes nothing too");
        assertEquals(tickAt(0), coordinator.lastCompletedTick());

        assertEquals(tickAt(1), coordinator.step());
        DatacenterSiteSnapshot restarted = assertPublished(coordinator, 1L);

        // A rebuilt site runs like a fresh one: same seeds, same inputs, same published step.
        DatacenterSiteCoordinator fresh =
                new DatacenterSiteCoordinator(site("ROOM-A", "ROOM-B"), STEP, RoomSeedPolicy.of(1234L));
        fresh.step();
        assertNotSame(restarted, fresh.lastSnapshot().orElseThrow());
        assertEquals(dump(fresh.lastSnapshot().orElseThrow()), dump(restarted),
                "the first tick after a rebuild is reproducible");
        assertNotEquals(beforeRestart, dump(restarted),
                "and it is the first tick again, not the second one the previous run had reached");
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Advancing a site: order, one execution per room and tick, confirmation and partial failure.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorAdvanceTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");

    // Probe: it watches the reads by value; it never supplies, replaces or alters a source.

    /**
     * Records which room executed which tick, through the internal workload-read observer.
     *
     * <p>It observes the <b>executions</b> of the rooms, not their clocks: a read happens only while a
     * room is running its systems, and the tick it reports is the one the room is standing on. Reads
     * and ticks are kept apart: {@link #executions()} holds one entry per room and tick, while
     * {@link #reads()} counts the per-server reads inside each of them, which a deduplicated sequence
     * alone would hide.
     *
     * <p>It receives two immutable values and nothing else: it cannot reach a model, a server, a
     * session or a source. Its only effect on a run is the prepared failure it may throw.
     */
    private static final class SiteProbe implements WorkloadReadObserver {

        private final List<String> executions = new ArrayList<>();
        private final Map<String, Integer> reads = new LinkedHashMap<>();
        private final RoomCode failingRoom;
        private final long failingTick;
        private final RuntimeException failure;

        SiteProbe() {
            this(null, 0L, null);
        }

        /** Fails {@code failingRoom} at {@code failingTick} by throwing {@code failure} itself. */
        SiteProbe(RoomCode failingRoom, long failingTick, RuntimeException failure) {
            this.failingRoom = failingRoom;
            this.failingTick = failingTick;
            this.failure = failure;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(key(room, tick.index()), 1, Integer::sum);
            if (reads.get(key(room, tick.index())) == 1) executions.add(key(room, tick.index()));
            if (room.equals(failingRoom) && tick.index() == failingTick) throw failure;
        }

        /** One entry per room and tick executed, in the order the executions happened. */
        List<String> executions() {
            return List.copyOf(executions);
        }

        /** A snapshot of the per-room-and-tick read counts, which a later comparison cannot falsify. */
        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }

        int reads(String key) {
            return reads.getOrDefault(key, 0);
        }

        static String key(RoomCode room, long tickIndex) {
            return room.value() + "@" + tickIndex;
        }
    }

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    /** A composition-ready room that repeats every local location, told apart only by code and factor. */
    private static DatacenterDefinition room(
            String roomCode,
            DatacenterDataInputMode mode,
            PowerInputGranularity powerGranularity,
            TemperatureInputGranularity temperatureGranularity,
            float workloadFactor
    ) {
        DatacenterDefinition base = base();
        boolean coupled = mode != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), workloadFactor));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                mode, powerGranularity, temperatureGranularity,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private static DatacenterDefinition utilization(String roomCode) {
        return room(roomCode, DatacenterDataInputMode.UTILIZATION_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.0f);
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition(name, scoped);
    }

    private static SimulationTick tickAt(long index, Duration step) {
        return new SimulationTick(index, step.multipliedBy(index), step);
    }

    /** Advances a site and checks the confirmed tick, the state and the agreement between both. */
    private static void assertAdvancesTo(DatacenterSiteCoordinator coordinator, long index, Duration step) {
        SimulationTick expected = tickAt(index, step);
        SimulationTick returned = coordinator.step();
        assertEquals(expected, returned, "tick " + index);
        assertEquals(expected, coordinator.lastCompletedTick(), "tick " + index);
        assertSame(returned, coordinator.lastCompletedTick(), "the returned tick is the confirmed one");
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(), "tick " + index);
    }

    // 1. Advancing sites of every shape

    @Test
    void shouldAdvanceTheDistributedScenarioFromReadyToActive() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());

        for (long index = 1; index <= 4; index++) assertAdvancesTo(coordinator, index, STEP);

        SimulationTick last = coordinator.lastCompletedTick();
        assertEquals(4L, last.index());
        assertEquals(Duration.ofMinutes(2), last.elapsedTime(), "four steps of 30 s accumulate exactly");
        assertEquals(STEP, last.deltaTime(), "the delta stays the common step");
    }

    @Test
    void shouldAdvanceASiteOfASingleRoom() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                DatacenterSiteDefinition.fromSingleRoom(base()), STEP, RoomSeedPolicy.of(1234L));

        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, STEP);
    }

    @Test
    void shouldAdvanceAHeterogeneousSiteDeclaredOutOfAlphabeticalOrder() {
        DatacenterSiteDefinition site = site("Mixed",
                utilization("ROOM-Z"),
                room("ROOM-PS", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-A", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-TR", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-M", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.AISLE, 1.0f));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L));

        List<RoomCode> declared = List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-PS"), ROOM_A,
                new RoomCode("ROOM-TR"), new RoomCode("ROOM-M"));
        assertEquals(declared, coordinator.roomCodes());

        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, STEP);
        assertEquals(declared, coordinator.roomCodes(), "advancing does not reorder anything");
    }

    @Test
    void shouldAccumulateAFractionalStepExactly() {
        Duration step = Duration.ofMillis(1_500);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("S", utilization("ROOM-A"), utilization("ROOM-B")), step, RoomSeedPolicy.of(1234L));

        for (long index = 1; index <= 4; index++) assertAdvancesTo(coordinator, index, step);
        assertEquals(Duration.ofMillis(6_000), coordinator.lastCompletedTick().elapsedTime());
        assertEquals(step, coordinator.lastCompletedTick().deltaTime());
    }

    // 2. The rooms really run, once each, in declaration order

    @Test
    void shouldExecuteEveryRoomOncePerTickInDeclarationOrder() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteDefinition site = site("S",
                utilization("ROOM-C"), utilization("ROOM-A"), utilization("ROOM-B"));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L), probe);

        assertEquals(List.of(), probe.executions(), "construction executes nothing");

        assertAdvancesTo(coordinator, 1L, STEP);
        assertEquals(List.of("ROOM-C@1", "ROOM-A@1", "ROOM-B@1"), probe.executions(),
                "declared order, not alphabetical, and exactly one execution per room");

        assertAdvancesTo(coordinator, 2L, STEP);
        assertEquals(List.of("ROOM-C@1", "ROOM-A@1", "ROOM-B@1", "ROOM-C@2", "ROOM-A@2", "ROOM-B@2"),
                probe.executions(), "a confirmed tick that skipped a room would be missing an entry here");

        // Reads are not ticks: each execution asked every server of the room for one sample.
        int servers = base().servers().size();
        for (String key : probe.executions()) assertEquals(servers, probe.reads(key), key);
    }

    @Test
    void shouldNotExecuteAnyRoomWhileTheSiteIsOnlyQueried() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("S", utilization("ROOM-A")), STEP, RoomSeedPolicy.of(1234L), probe);
        assertAdvancesTo(coordinator, 1L, STEP);

        for (int i = 0; i < 4; i++) {
            coordinator.state();
            coordinator.lastCompletedTick();
            coordinator.roomCodes();
        }
        assertEquals(List.of("ROOM-A@1"), probe.executions(), "querying executes nothing");
    }

    // 3. Partial failure

    @Test
    void shouldStopTheWholeSiteWhenTheSecondRoomFailsOnTheSecondTick() {
        IllegalStateException expected = new IllegalStateException("workload feed lost in ROOM-B");
        SiteProbe probe = new SiteProbe(ROOM_B, 2L, expected);
        DatacenterSiteDefinition site = site("S",
                utilization("ROOM-A"), utilization("ROOM-B"), utilization("ROOM-C"));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L), probe);

        assertAdvancesTo(coordinator, 1L, STEP);
        assertEquals(List.of("ROOM-A@1", "ROOM-B@1", "ROOM-C@1"), probe.executions());

        DatacenterSiteCoordinationException failure =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertSame(expected, failure.getCause(), "the very exception the room threw, wrapped once");
        assertEquals("workload feed lost in ROOM-B", failure.getCause().getMessage());
        assertNull(failure.getCause().getCause(), "the cause is not wrapped twice");

        // The first room completed, the second started and failed, the third never ran the second tick.
        assertEquals(List.of("ROOM-A@1", "ROOM-B@1", "ROOM-C@1", "ROOM-A@2", "ROOM-B@2"),
                probe.executions());
        assertEquals(base().servers().size(), probe.reads("ROOM-A@2"), "ROOM-A ran the whole tick");
        assertEquals(1, probe.reads("ROOM-B@2"), "ROOM-B failed on its first sample of the tick");
        assertEquals(0, probe.reads("ROOM-C@2"), "ROOM-C was never visited");

        // The site is stopped and the global time stays on the last tick that completed everywhere.
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(1L, STEP), coordinator.lastCompletedTick());

        // Two further attempts are rejected without touching a single room. The sequence alone could
        // hide a new read of a tick already seen, so the read counts are compared as well.
        List<String> executionsAfterFailure = probe.executions();
        Map<String, Integer> readsAfterFailure = probe.reads();
        for (int i = 0; i < 2; i++) {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, coordinator::step);
            assertTrue(rejected.getMessage().contains("failed"), rejected.getMessage());
            assertNotSame(expected, rejected, "a rejected call is a different attempt, not the old failure");
            assertEquals(executionsAfterFailure, probe.executions(), "a rejected call executes nothing");
            assertEquals(readsAfterFailure, probe.reads(), "a rejected call reads nothing");
            assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
            assertEquals(tickAt(1L, STEP), coordinator.lastCompletedTick());
        }
    }

    @Test
    void shouldLeaveTheOriginIntactWhenTheFirstTickFails() {
        IllegalStateException expected = new IllegalStateException("workload feed lost in ROOM-B");
        SiteProbe probe = new SiteProbe(ROOM_B, 1L, expected);
        DatacenterSiteDefinition site = site("S",
                utilization("ROOM-A"), utilization("ROOM-B"), utilization("ROOM-C"));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L), probe);
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());

        DatacenterSiteCoordinationException failure =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertSame(expected, failure.getCause(), "the very exception the room threw, wrapped once");
        assertEquals("workload feed lost in ROOM-B", failure.getCause().getMessage());
        assertEquals(1, probe.reads("ROOM-B@1"), "ROOM-B failed on its first read");

        assertEquals(List.of("ROOM-A@1", "ROOM-B@1"), probe.executions(), "ROOM-C was never visited");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        SimulationTick origin = coordinator.lastCompletedTick();
        assertEquals(0L, origin.index(), "the origin is intact");
        assertEquals(Duration.ZERO, origin.elapsedTime());
        assertEquals(STEP, origin.deltaTime());
        assertEquals(List.of(ROOM_A, ROOM_B, ROOM_C), coordinator.roomCodes(), "the identities survive");
    }

    @Test
    void shouldLetAHealthyCoordinatorKeepGoingAfterAnotherOneFailed() {
        DatacenterSiteDefinition site = site("S",
                utilization("ROOM-A"), utilization("ROOM-B"), utilization("ROOM-C"));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        DatacenterSiteCoordinator healthy = new DatacenterSiteCoordinator(site, STEP, policy);
        assertAdvancesTo(healthy, 1L, STEP);

        IllegalStateException expected = new IllegalStateException("workload feed lost in ROOM-B");
        DatacenterSiteCoordinator broken = new DatacenterSiteCoordinator(site, STEP, policy,
                new SiteProbe(ROOM_B, 2L, expected));
        assertAdvancesTo(broken, 1L, STEP);
        assertSame(expected,
                assertThrows(DatacenterSiteCoordinationException.class, broken::step).getCause());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, broken.state());

        // The healthy one was built from the same arguments and is unaffected.
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, healthy.state());
        for (long index = 2; index <= 4; index++) assertAdvancesTo(healthy, index, STEP);
        assertEquals(tickAt(1L, STEP), broken.lastCompletedTick(), "the failed site did not move");
    }
}

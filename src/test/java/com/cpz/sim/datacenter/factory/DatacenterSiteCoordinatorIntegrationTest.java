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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole life of a coordinator: long runs, failure, blocking, recovery and isolation.
 *
 * <h2>What these tests can and cannot see</h2>
 * <p>A coordinator exposes its state, its confirmed tick, its room codes and its two diagnoses, and
 * nothing else. The only window into what the rooms actually did is {@link WorkloadReadObserver}, which
 * reports a {@link RoomCode} and a {@link SimulationTick} <b>on workload reads only</b>. So these tests
 * verify, directly: the order of the traversal, which room executed which tick, how many samples each
 * execution asked for, the confirmed times, the states and the diagnoses.
 *
 * <p>What they do <b>not</b> verify, on purpose:
 * <ul>
 *   <li><b>Physical reproducibility.</b> That two runs of a room produce the same temperatures, powers
 *       and samples is proved in {@code DatacenterSiteSessionIsolationTest} (MS03c) against isolated
 *       controls. It is not re-derived here, and equal clocks are never taken as evidence of equal
 *       physics.</li>
 *   <li><b>Rooms that read no workload.</b> A {@code POWER_DRIVEN} or {@code TEMPERATURE_DRIVEN} room
 *       reports nothing to the observer, so its activity is covered here only through the coordinator's
 *       own guarantees. Observing it per room needs the snapshots of MS05.</li>
 * </ul>
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorIntegrationTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    /** A fractional step: 1.5 s accumulates exactly as a {@link Duration} and never as a double. */
    private static final Duration FRACTIONAL_STEP = Duration.ofMillis(1_500);
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final int LONG_RUN_TICKS = 100;

    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");

    // Probe

    /**
     * Records the traversal and can fail a given room at a given tick of a given cycle.
     *
     * <p>A <b>cycle</b> is a run between restarts, counted by the test and never by the probe, because
     * the observer survives a rebuild on purpose. Without it, tick 1 of the run before a restart and
     * tick 1 of the run after it would be the same key and could not be told apart.
     *
     * <p>An execution and a read are different things: {@link #executions()} holds one entry per
     * contiguous execution of a room at a tick, {@link #reads()} counts the per-server samples inside
     * each of them.
     */
    private static final class CycleProbe implements WorkloadReadObserver {

        private final List<String> executions = new ArrayList<>();
        private final Map<String, Integer> reads = new LinkedHashMap<>();
        private final Map<String, RuntimeException> scheduled = new HashMap<>();
        private int cycle = 1;

        /** Makes {@code room} fail once at {@code tick} of {@code cycle}, with its own exception. */
        RuntimeException failAt(int cycle, RoomCode room, long tick, String message) {
            RuntimeException failure = new IllegalStateException(message);
            scheduled.put(key(cycle, room, tick), failure);
            return failure;
        }

        /** Starts a new cycle, which the test calls right after a restart. */
        void nextCycle() {
            cycle++;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            String key = key(cycle, room, tick.index());
            reads.merge(key, 1, Integer::sum);
            if (executions.isEmpty() || !executions.getLast().equals(key)) executions.add(key);
            RuntimeException scheduledFailure = scheduled.remove(key);
            if (scheduledFailure != null) throw scheduledFailure;
        }

        List<String> executions() {
            return List.copyOf(executions);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }

        int reads(String key) {
            return reads.getOrDefault(key, 0);
        }

        int mark() {
            return executions.size();
        }

        /** Executions recorded after a mark, which is what happened since then. */
        List<String> executionsSince(int mark) {
            return List.copyOf(executions.subList(mark, executions.size()));
        }

        /** The executions of one cycle, with the cycle prefix removed so two cycles can be compared. */
        List<String> traversalOf(int cycle) {
            String prefix = cycle + "/";
            return executions.stream().filter(entry -> entry.startsWith(prefix))
                    .map(entry -> entry.substring(prefix.length())).toList();
        }

        static String key(int cycle, RoomCode room, long tick) {
            return cycle + "/" + room.value() + "@" + tick;
        }
    }

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    /** A room of the composition fixture: same racks, slots and servers, only the code differs. */
    private static DatacenterDefinition room(
            String roomCode,
            DatacenterDataInputMode mode,
            PowerInputGranularity power,
            TemperatureInputGranularity temperature,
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
                mode, power, temperature,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private static DatacenterDefinition utilization(String roomCode) {
        return room(roomCode, DatacenterDataInputMode.UTILIZATION_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.0f);
    }

    private static DatacenterSiteDefinition site(DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    /**
     * A small heterogeneous site: six rooms declared out of alphabetical order, every input mode and
     * both granularities, all repeating the same columns, rack codes and slots.
     */
    private static DatacenterSiteDefinition heterogeneousSite() {
        return site(
                utilization("ROOM-Z"),
                room("ROOM-PS", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                utilization("ROOM-M"),
                room("ROOM-PR", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-TR", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-TA", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.AISLE, 1.0f));
    }

    private static List<RoomCode> heterogeneousCodes() {
        return List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-PS"), new RoomCode("ROOM-M"),
                new RoomCode("ROOM-PR"), new RoomCode("ROOM-TR"), new RoomCode("ROOM-TA"));
    }

    /** Derived seeds for most rooms and an explicit one for a room that must not change on a restart. */
    private static RoomSeedPolicy mixedSeeds() {
        return RoomSeedPolicy.of(4321L, Map.of(new RoomCode("ROOM-M"), 1234L));
    }

    /** The expected tick after {@code index} confirmed advances, computed apart from the coordinator. */
    private static SimulationTick tickAt(long index, Duration step) {
        return new SimulationTick(index, step.multipliedBy(index), step);
    }

    /** Advances one tick and checks everything a coordinator exposes about it. */
    private static void assertAdvancesTo(
            DatacenterSiteCoordinator coordinator,
            long index,
            Duration step,
            List<RoomCode> codes
    ) {
        SimulationTick expected = tickAt(index, step);
        SimulationTick returned = coordinator.step();
        assertEquals(expected, returned, "returned tick " + index);
        assertSame(returned, coordinator.lastCompletedTick(), "the returned tick is the confirmed one");
        assertEquals(expected, coordinator.lastCompletedTick(), "confirmed tick " + index);
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(), "tick " + index);
        assertEquals(codes, coordinator.roomCodes(), "tick " + index);
        assertTrue(coordinator.lastFailure().isEmpty(), "tick " + index);
        assertTrue(coordinator.lastRestartFailure().isEmpty(), "tick " + index);
    }

    private static void assertReadyAtOrigin(DatacenterSiteCoordinator coordinator, Duration step) {
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(tickAt(0, step), coordinator.lastCompletedTick());
        assertEquals(step, coordinator.lastCompletedTick().deltaTime(), "the common step survives");
        assertTrue(coordinator.lastFailure().isEmpty());
        assertTrue(coordinator.lastRestartFailure().isEmpty());
    }

    // 1. A long run, a restart, and the same run again

    @Test
    void shouldAdvanceAHundredTicksAndRepeatTheTraversalAfterARestart() {
        List<RoomCode> codes = heterogeneousCodes();
        CycleProbe probe = new CycleProbe();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                heterogeneousSite(), FRACTIONAL_STEP, mixedSeeds(), probe);
        assertReadyAtOrigin(coordinator, FRACTIONAL_STEP);
        assertEquals(codes, coordinator.roomCodes());

        for (long index = 1; index <= LONG_RUN_TICKS; index++)
            assertAdvancesTo(coordinator, index, FRACTIONAL_STEP, codes);

        // 100 steps of 1.5 s are exactly 150 s, with no drift and no rounding.
        assertEquals(Duration.ofSeconds(150), coordinator.lastCompletedTick().elapsedTime());
        List<String> firstRun = probe.traversalOf(1);
        Map<String, Integer> readsBeforeRestart = probe.reads();

        int mark = probe.mark();
        coordinator.restart();
        probe.nextCycle();

        assertReadyAtOrigin(coordinator, FRACTIONAL_STEP);
        assertEquals(codes, coordinator.roomCodes(), "the rebuild keeps the declared order");
        assertEquals(List.of(), probe.executionsSince(mark), "rebuilding reads nothing");

        for (long index = 1; index <= LONG_RUN_TICKS; index++)
            assertAdvancesTo(coordinator, index, FRACTIONAL_STEP, codes);
        assertEquals(Duration.ofSeconds(150), coordinator.lastCompletedTick().elapsedTime());
        assertEquals(firstRun, probe.traversalOf(2), "the rebuilt site repeats the same traversal");

        // And a coordinator built from scratch with the same arguments traverses it the same way.
        CycleProbe fresh = new CycleProbe();
        DatacenterSiteCoordinator other = new DatacenterSiteCoordinator(
                heterogeneousSite(), FRACTIONAL_STEP, mixedSeeds(), fresh);
        for (long index = 1; index <= LONG_RUN_TICKS; index++)
            assertAdvancesTo(other, index, FRACTIONAL_STEP, codes);

        assertEquals(firstRun, fresh.traversalOf(1), "a fresh coordinator traverses it the same way");
        for (Map.Entry<String, Integer> entry : fresh.reads().entrySet())
            assertEquals(entry.getValue(), readsBeforeRestart.get(entry.getKey()), entry.getKey());

        // The two rooms that read workload are visited in declared order, once per tick each.
        assertEquals(2 * LONG_RUN_TICKS, firstRun.size(), "two reading rooms over a hundred ticks");
        assertEquals(List.of("ROOM-Z@1", "ROOM-M@1", "ROOM-Z@2", "ROOM-M@2"), firstRun.subList(0, 4));
        int servers = base().servers().size();
        for (String key : fresh.executions())
            assertEquals(servers, fresh.reads(key), key + " asked every server of its room once");
    }

    // 2. Failure, blocking and recovery, twice, while another site keeps advancing

    @Test
    void shouldSurviveRepeatedFailureBlockingAndRecoveryWhileAnotherSiteAdvances() {
        // Declared out of alphabetical order: ROOM-C first, then ROOM-A, then ROOM-B.
        DatacenterSiteDefinition site = site(utilization("ROOM-C"), utilization("ROOM-A"), utilization("ROOM-B"));
        List<RoomCode> codes = List.of(ROOM_C, ROOM_A, ROOM_B);
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        int servers = base().servers().size();

        CycleProbe probe = new CycleProbe();
        RuntimeException firstFault = probe.failAt(1, ROOM_A, 3L, "cycle 1: ROOM-A lost its feed at tick 3");
        RuntimeException secondFault = probe.failAt(2, ROOM_B, 5L, "cycle 2: ROOM-B lost its feed at tick 5");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, STEP, policy, probe);

        // A peer built from the same arguments, with its own probe, advanced between every operation.
        CycleProbe peerProbe = new CycleProbe();
        DatacenterSiteCoordinator peer = new DatacenterSiteCoordinator(site, STEP, policy, peerProbe);
        long[] peerTick = {0L};
        Runnable advancePeer = () -> {
            peerTick[0]++;
            assertAdvancesTo(peer, peerTick[0], STEP, codes);
        };

        // --- Cycle 1: a healthy stretch, then ROOM-A fails in the middle of tick 3 ---
        for (long index = 1; index <= 2; index++) {
            assertAdvancesTo(coordinator, index, STEP, codes);
            advancePeer.run();
        }

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure first = thrown.failure();
        assertSame(firstFault, thrown.getCause(), "cycle 1: the very exception the room threw");
        assertEquals(expected(SiteStepFailurePhase.ROOM_EXECUTION, tickAt(2, STEP), tickAt(3, STEP),
                ROOM_A, List.of(ROOM_C), List.of(ROOM_B), firstFault), first, "cycle 1 diagnosis");
        assertSame(first, coordinator.lastFailure().orElseThrow());
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(2, STEP), coordinator.lastCompletedTick(), "cycle 1: the confirmed tick holds");

        // ROOM-C completed the tick, ROOM-A stopped on its first read, ROOM-B never started it.
        assertEquals(servers, probe.reads(CycleProbe.key(1, ROOM_C, 3L)));
        assertEquals(1, probe.reads(CycleProbe.key(1, ROOM_A, 3L)));
        assertEquals(0, probe.reads(CycleProbe.key(1, ROOM_B, 3L)));
        advancePeer.run();

        // --- Two rejected advances change nothing at all ---
        List<String> blockedExecutions = probe.executions();
        Map<String, Integer> blockedReads = probe.reads();
        for (int attempt = 1; attempt <= 2; attempt++) {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, coordinator::step);
            assertNotEquals(DatacenterSiteCoordinationException.class, rejected.getClass(),
                    "rejection " + attempt + " is not an attempt");
            assertSame(first, coordinator.lastFailure().orElseThrow(), "rejection " + attempt);
            assertEquals(tickAt(2, STEP), coordinator.lastCompletedTick(), "rejection " + attempt);
            assertEquals(blockedExecutions, probe.executions(), "rejection " + attempt);
            assertEquals(blockedReads, probe.reads(), "rejection " + attempt);
            advancePeer.run();
        }

        // --- Restart, then advance past the tick that failed ---
        int mark = probe.mark();
        coordinator.restart();
        probe.nextCycle();
        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(), probe.executionsSince(mark), "cycle 2: rebuilding reads nothing");
        assertEquals(codes, coordinator.roomCodes());

        for (long index = 1; index <= 4; index++) {
            assertAdvancesTo(coordinator, index, STEP, codes);
            advancePeer.run();
        }
        assertEquals(tickAt(4, STEP), coordinator.lastCompletedTick(), "past the tick that failed before");

        // --- Cycle 2: a different room, at a different tick, and this one is the last declared ---
        DatacenterSiteCoordinationException second =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertSame(secondFault, second.getCause(), "cycle 2: the very exception the room threw");
        assertEquals(expected(SiteStepFailurePhase.ROOM_EXECUTION, tickAt(4, STEP), tickAt(5, STEP),
                ROOM_B, List.of(ROOM_C, ROOM_A), List.of(), secondFault), second.failure(),
                "cycle 2 diagnosis: nothing is pending behind the last declared room");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(4, STEP), coordinator.lastCompletedTick());
        assertEquals(servers, probe.reads(CycleProbe.key(2, ROOM_C, 5L)));
        assertEquals(servers, probe.reads(CycleProbe.key(2, ROOM_A, 5L)));
        assertEquals(1, probe.reads(CycleProbe.key(2, ROOM_B, 5L)));
        advancePeer.run();

        // The first diagnosis is an immutable value and is still exactly what it was.
        assertEquals(expected(SiteStepFailurePhase.ROOM_EXECUTION, tickAt(2, STEP), tickAt(3, STEP),
                ROOM_A, List.of(ROOM_C), List.of(ROOM_B), firstFault), first, "the first diagnosis holds");
        assertNotEquals(first, second.failure());

        // --- Final recovery, and several healthy steps ---
        coordinator.restart();
        probe.nextCycle();
        assertReadyAtOrigin(coordinator, STEP);
        for (long index = 1; index <= 6; index++) {
            assertAdvancesTo(coordinator, index, STEP, codes);
            advancePeer.run();
        }
        assertEquals(expected(SiteStepFailurePhase.ROOM_EXECUTION, tickAt(2, STEP), tickAt(3, STEP),
                ROOM_A, List.of(ROOM_C), List.of(ROOM_B), firstFault), first,
                "and still holds after the second failure and the final restart");

        // --- The peer never noticed any of it ---
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, peer.state());
        assertEquals(tickAt(peerTick[0], STEP), peer.lastCompletedTick());
        assertTrue(peer.lastFailure().isEmpty(), "the peer never failed");
        assertTrue(peer.lastRestartFailure().isEmpty());

        List<String> peerRun = peerProbe.traversalOf(1);
        assertEquals(3 * peerTick[0], peerRun.size(), "three rooms on every one of its ticks, no gaps");
        for (long index = 1; index <= peerTick[0]; index++)
            assertEquals(List.of("ROOM-C@" + index, "ROOM-A@" + index, "ROOM-B@" + index),
                    peerRun.subList((int) (3 * (index - 1)), (int) (3 * index)), "peer tick " + index);

        // A control built the same way and advanced the same number of times traverses it identically.
        CycleProbe controlProbe = new CycleProbe();
        DatacenterSiteCoordinator control = new DatacenterSiteCoordinator(site, STEP, policy, controlProbe);
        for (long index = 1; index <= peerTick[0]; index++) assertAdvancesTo(control, index, STEP, codes);
        assertEquals(controlProbe.traversalOf(1), peerRun, "the peer matches an undisturbed control");
        assertEquals(controlProbe.reads().size(), peerProbe.reads().size());
    }

    /** Builds the diagnosis a room-scoped failure must produce, to compare it as one value. */
    private static SiteStepFailure expected(
            SiteStepFailurePhase phase,
            SimulationTick lastCompleted,
            SimulationTick target,
            RoomCode room,
            List<RoomCode> completed,
            List<RoomCode> pending,
            RuntimeException cause
    ) {
        return new SiteStepFailure(phase, lastCompleted, Optional.of(target), Optional.of(room),
                completed, pending, Optional.empty(), Optional.empty(),
                cause.getClass(), Optional.ofNullable(cause.getMessage()));
    }

    // 3. The distributed configuration

    @Test
    void shouldAdvanceRestartAndRepeatTheDistributedScenario() {
        DatacenterSiteDefinition scenario = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        List<RoomCode> codes = List.of(new RoomCode("ROOM-01"), new RoomCode("ROOM-02"));
        CycleProbe probe = new CycleProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario, STEP, RoomSeedPolicy.of(1234L), probe);

        assertEquals(codes, coordinator.roomCodes(), "declared order, as the file lists them");
        for (long index = 1; index <= 2; index++) assertAdvancesTo(coordinator, index, STEP, codes);
        assertEquals(Duration.ofMinutes(1), coordinator.lastCompletedTick().elapsedTime());

        int mark = probe.mark();
        coordinator.restart();
        probe.nextCycle();
        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(), probe.executionsSince(mark), "rebuilding reads nothing");

        for (long index = 1; index <= 2; index++) assertAdvancesTo(coordinator, index, STEP, codes);
        assertEquals(Duration.ofMinutes(1), coordinator.lastCompletedTick().elapsedTime());

        // Both rooms really ran, in declared order, once per tick, before and after the rebuild.
        assertEquals(List.of("ROOM-01@1", "ROOM-02@1", "ROOM-01@2", "ROOM-02@2"), probe.traversalOf(1));
        assertEquals(probe.traversalOf(1), probe.traversalOf(2));
        for (String traversed : probe.traversalOf(1)) {
            int before = probe.reads("1/" + traversed);
            // ROOM-01 declares offline servers, which are not fed, so the count is read, not assumed.
            assertTrue(before > 0, traversed + " read at least one server");
            assertEquals(before, probe.reads("2/" + traversed),
                    traversed + " asked for exactly as many samples after the rebuild as before");
        }
    }

    // 4. A defensive phase that the real interfaces can reach

    @Test
    void shouldDiagnoseTargetPreparationWhenTheElapsedTimeWouldOverflow() {
        // A room with no coupled room-air model, which is what bounds a tick to one day. The step is
        // not physically meaningful: it exists to put the elapsed time one step short of overflowing,
        // so the arithmetic of the coordinator, and nothing else, is what fails on the second tick.
        DatacenterDefinition uncoupled = room("ROOM-X", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.0f);
        Duration step = Duration.ofSeconds(Long.MAX_VALUE / 2 + 1);
        List<RoomCode> codes = List.of(new RoomCode("ROOM-X"));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site(uncoupled), step, RoomSeedPolicy.of(1234L));

        assertAdvancesTo(coordinator, 1L, step, codes);
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        assertEquals(tickAt(1, step), published.tick(), "the first tick published its own snapshot");
        assertEquals(codes, List.copyOf(published.rooms().keySet()));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure failure = thrown.failure();

        // The failure is the coordinator's own arithmetic, before any room was touched.
        assertEquals(SiteStepFailurePhase.TARGET_PREPARATION, failure.phase());
        assertEquals(ArithmeticException.class, failure.causeType());
        assertEquals(ArithmeticException.class, thrown.getCause().getClass(),
                "the diagnosis does not hide the original exception");
        assertEquals(Optional.empty(), failure.targetTick(), "the target was never computed");
        assertEquals(Optional.empty(), failure.room(), "no room is involved");
        assertEquals(List.of(), failure.completedRooms());
        assertEquals(codes, failure.pendingRooms(), "every room is still pending");
        assertEquals(List.of(), failure.capturedRooms(),
                "capturing never started, so no capture is implied by the absent target either");
        assertEquals(tickAt(1, step), failure.lastCompletedTick());

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(1, step), coordinator.lastCompletedTick(), "the confirmed tick is untouched");
        // The failure happened before any room was touched, so the publication of the previous tick is
        // untouched too: the same instance, still describing tick 1.
        assertSame(published, coordinator.lastSnapshot().orElseThrow(),
                "an attempt that never started keeps the whole published pair");
        assertEquals(tickAt(1, step), published.tick());

        // And the site is rebuildable from there like any other failed one.
        coordinator.restart();
        assertReadyAtOrigin(coordinator, step);
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "a rebuilt site publishes nothing");
        assertAdvancesTo(coordinator, 1L, step, codes);
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
    }
}

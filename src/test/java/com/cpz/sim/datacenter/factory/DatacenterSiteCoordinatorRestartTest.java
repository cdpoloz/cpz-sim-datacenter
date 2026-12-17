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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Restarting a site: rebuilding from the original arguments, and what a restart leaves behind.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorRestartTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");
    private static final RoomCode ROOM_C = new RoomCode("ROOM-C");

    /** How often a probe makes its room fail. */
    private enum Failing { NEVER, ONCE, ALWAYS }

    /**
     * Records which room executed which tick, and can fail one room at one tick.
     *
     * <p>Its own record of what it saw is <b>not</b> reset by a restart: that is how a test can tell
     * what the rebuilt sessions executed apart from what the previous ones did.
     */
    private static final class SiteProbe implements WorkloadReadObserver {

        private final List<String> executions = new ArrayList<>();
        private final Map<String, Integer> reads = new LinkedHashMap<>();
        private final RoomCode failingRoom;
        private final long failingTick;
        private final Failing failing;
        private int failures;

        SiteProbe() {
            this(null, 0L, Failing.NEVER);
        }

        SiteProbe(RoomCode failingRoom, long failingTick, Failing failing) {
            this.failingRoom = failingRoom;
            this.failingTick = failingTick;
            this.failing = failing;
        }

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            String key = room.value() + "@" + tick.index();
            reads.merge(key, 1, Integer::sum);
            // One entry per contiguous execution, not per distinct key: a rebuilt site runs tick 1
            // again, and a list that deduplicated by key would hide that second execution entirely.
            if (executions.isEmpty() || !executions.getLast().equals(key)) executions.add(key);
            if (!room.equals(failingRoom) || tick.index() != failingTick) return;
            if (failing == Failing.NEVER || (failing == Failing.ONCE && failures > 0)) return;
            failures++;
            // A fresh instance each time, so two failures can never be mistaken for one retained.
            throw new IllegalStateException("workload feed lost in " + room.value() + " #" + failures);
        }

        List<String> executions() {
            return List.copyOf(executions);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }

        /** Executions recorded after a given point, which is what a rebuilt site ran. */
        List<String> executionsSince(int mark) {
            return List.copyOf(executions.subList(mark, executions.size()));
        }

        int mark() {
            return executions.size();
        }
    }

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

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

    private static DatacenterSiteDefinition site(DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static DatacenterSiteDefinition threeRooms() {
        return site(utilization("ROOM-A"), utilization("ROOM-B"), utilization("ROOM-C"));
    }

    private static SimulationTick tickAt(long index, Duration step) {
        return new SimulationTick(index, step.multipliedBy(index), step);
    }

    /** Asserts a site that is ready at the origin of its logical time, with no diagnosis left. */
    private static void assertReadyAtOrigin(DatacenterSiteCoordinator coordinator, Duration step) {
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(tickAt(0, step), coordinator.lastCompletedTick());
        assertTrue(coordinator.lastFailure().isEmpty(), "a rebuilt site carries no advance diagnosis");
        assertTrue(coordinator.lastRestartFailure().isEmpty(), "nor a restart one");
    }

    private static void assertAdvancesTo(DatacenterSiteCoordinator coordinator, long index, Duration step) {
        assertEquals(tickAt(index, step), coordinator.step(), "tick " + index);
        assertEquals(tickAt(index, step), coordinator.lastCompletedTick(), "tick " + index);
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(), "tick " + index);
    }

    // 1. The three transitions

    @Test
    void shouldRebuildFromReadyWithoutAdvancingOrReadingAnything() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);
        List<RoomCode> codes = coordinator.roomCodes();

        coordinator.restart();

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(codes, coordinator.roomCodes(), "the same rooms, in the same order");
        assertEquals(List.of(), probe.executions(), "restarting reads nothing");
        assertAdvancesTo(coordinator, 1L, STEP);
    }

    @Test
    void shouldRebuildFromActiveAndStartTheGlobalTimeAgainFromTheOrigin() {
        SiteProbe probe = new SiteProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);
        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, STEP);
        List<String> before = probe.executions();
        int mark = probe.mark();

        coordinator.restart();

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(before, probe.executions(), "no room ran while rebuilding");

        assertAdvancesTo(coordinator, 1L, STEP);
        // The rooms report tick 1 again: their own clocks went back, which only a rebuild does.
        // Zeroing the global counter alone would leave them at tick 3 and fail the readiness check.
        assertEquals(List.of("ROOM-A@1", "ROOM-B@1", "ROOM-C@1"), probe.executionsSince(mark));
        assertEquals(2 * base().servers().size(), probe.reads().get("ROOM-A@1"),
                "the rebuilt room read tick 1 a second time, on top of the first run");
    }

    @Test
    void shouldRebuildFromFailedAndAdvancePastTheTickThatFailed() {
        SiteProbe probe = new SiteProbe(ROOM_B, 2L, Failing.ONCE);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);

        assertAdvancesTo(coordinator, 1L, STEP);
        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, thrown.failure().phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertThrows(IllegalStateException.class, coordinator::step, "a failed site rejects advances");
        int mark = probe.mark();

        coordinator.restart();

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(), probe.executionsSince(mark), "rebuilding ran no room");
        for (long index = 1; index <= 4; index++) assertAdvancesTo(coordinator, index, STEP);
        assertEquals(tickAt(4, STEP), coordinator.lastCompletedTick(), "well past the tick that failed");
    }

    @Test
    void shouldAcceptConsecutiveRestartsFromEveryState() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L));

        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);

        assertAdvancesTo(coordinator, 1L, STEP);
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        assertAdvancesTo(coordinator, 1L, STEP);
    }

    // 2. Sites of every shape

    @Test
    void shouldRebuildASingleRoomSiteAndTheDistributedScenario() {
        DatacenterSiteCoordinator single = new DatacenterSiteCoordinator(
                DatacenterSiteDefinition.fromSingleRoom(base()), STEP, RoomSeedPolicy.of(1234L));
        assertAdvancesTo(single, 1L, STEP);
        single.restart();
        assertReadyAtOrigin(single, STEP);
        assertEquals(List.of(new RoomCode("ROOM-01")), single.roomCodes());
        assertAdvancesTo(single, 1L, STEP);

        DatacenterSiteDefinition scenario = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        DatacenterSiteCoordinator distributed =
                new DatacenterSiteCoordinator(scenario, STEP, RoomSeedPolicy.of(1234L));
        for (long index = 1; index <= 2; index++) assertAdvancesTo(distributed, index, STEP);
        distributed.restart();
        assertReadyAtOrigin(distributed, STEP);
        assertEquals(List.of(new RoomCode("ROOM-01"), new RoomCode("ROOM-02")), distributed.roomCodes());
        assertAdvancesTo(distributed, 1L, STEP);
    }

    @Test
    void shouldRebuildAHeterogeneousSiteWithOverriddenSeedsAndAFractionalStep() {
        Duration step = Duration.ofMillis(1_500);
        // Non-alphabetical order, repeated local locations, every mode and both granularities.
        DatacenterSiteDefinition site = site(
                utilization("ROOM-Z"),
                room("ROOM-M", DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, 1.0f),
                room("ROOM-A", DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.AISLE, 1.0f));
        // One derived seed and one explicit override, neither of which a restart may change.
        RoomSeedPolicy policy = RoomSeedPolicy.of(4321L, Map.of(new RoomCode("ROOM-Z"), 1234L));
        List<RoomCode> declared = List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-M"), ROOM_A);

        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step, policy);
        assertEquals(declared, coordinator.roomCodes());
        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, step);
        assertEquals(Duration.ofMillis(4_500), coordinator.lastCompletedTick().elapsedTime());

        coordinator.restart();

        assertReadyAtOrigin(coordinator, step);
        assertEquals(declared, coordinator.roomCodes(), "order and identities survive the rebuild");
        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, step);
        assertEquals(Duration.ofMillis(4_500), coordinator.lastCompletedTick().elapsedTime());
    }

    // 3. A rebuilt site runs like a fresh one

    @Test
    void shouldRunLikeAFreshCoordinatorAfterARestart() {
        SiteProbe restarted = new SiteProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), restarted);
        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, STEP);
        int mark = restarted.mark();
        coordinator.restart();
        for (long index = 1; index <= 3; index++) assertAdvancesTo(coordinator, index, STEP);

        SiteProbe reference = new SiteProbe();
        DatacenterSiteCoordinator fresh =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), reference);
        for (long index = 1; index <= 3; index++) assertAdvancesTo(fresh, index, STEP);

        // What a coordinator can show is the traversal: who ran, in which order, at which tick, and how
        // many samples each execution asked for. That the physics repeats is MS03c's, proved there
        // against isolated controls, and is not re-derived here through any model accessor.
        assertEquals(reference.executions(), restarted.executionsSince(mark));
        assertEquals(reference.reads().keySet(), restarted.reads().keySet());
        for (String key : reference.reads().keySet())
            assertEquals(2 * reference.reads().get(key), restarted.reads().get(key),
                    key + " ran once before the restart and once after");
        assertEquals(coordinator.lastCompletedTick(), fresh.lastCompletedTick());
        assertEquals(coordinator.roomCodes(), fresh.roomCodes());
    }

    // 4. Failures around a restart

    @Test
    void shouldRejectARestartAskedForFromInsideAnAdvance() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        List<String> reads = new ArrayList<>();
        WorkloadReadObserver reentrant = (room, tick) -> {
            reads.add(room.value() + "@" + tick.index());
            holder.get().restart();
        };
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        // The rejection travels out of the read and is handled as any other failure of that read.
        assertEquals(IllegalStateException.class, thrown.getCause().getClass());
        assertTrue(thrown.getCause().getMessage().contains("cannot be restarted"),
                thrown.getCause().getMessage());
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, thrown.failure().phase());
        assertEquals(Optional.of(ROOM_A), thrown.failure().room());
        assertEquals(List.of("ROOM-A@1"), reads, "it stopped on the very first read");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        // A rejected restart is not a restart attempt: it leaves no restart diagnosis.
        assertTrue(coordinator.lastRestartFailure().isEmpty());

        // Outside an advance the same call rebuilds normally.
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
    }

    @Test
    void shouldFailAgainWithANewDiagnosisWhenTheCausePersists() {
        SiteProbe probe = new SiteProbe(ROOM_B, 2L, Failing.ALWAYS);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), probe);

        assertAdvancesTo(coordinator, 1L, STEP);
        SiteStepFailure first = assertThrows(DatacenterSiteCoordinationException.class,
                coordinator::step).failure();

        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        assertAdvancesTo(coordinator, 1L, STEP);
        SiteStepFailure second = assertThrows(DatacenterSiteCoordinationException.class,
                coordinator::step).failure();

        assertNotSame(first, second, "the second failure is diagnosed anew, not the retained one");
        assertSame(second, coordinator.lastFailure().orElseThrow());
        assertEquals(first.phase(), second.phase());
        assertEquals(first.targetTick(), second.targetTick());
        assertEquals(first.room(), second.room());
        assertEquals(first.completedRooms(), second.completedRooms());
        assertEquals(first.pendingRooms(), second.pendingRooms());
        // Different occurrences of the fault, so it really ran a second time.
        assertEquals(Optional.of("workload feed lost in ROOM-B #1"), first.causeMessage());
        assertEquals(Optional.of("workload feed lost in ROOM-B #2"), second.causeMessage());
        assertNotEquals(first.causeMessage(), second.causeMessage());
    }

    @Test
    void shouldLeaveOtherCoordinatorsUntouchedWhenOneIsRestarted() {
        DatacenterSiteDefinition site = threeRooms();
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        DatacenterSiteCoordinator healthy = new DatacenterSiteCoordinator(site, STEP, policy);
        DatacenterSiteCoordinator restarted = new DatacenterSiteCoordinator(site, STEP, policy);

        for (long index = 1; index <= 3; index++) assertAdvancesTo(healthy, index, STEP);
        assertAdvancesTo(restarted, 1L, STEP);

        restarted.restart();

        assertReadyAtOrigin(restarted, STEP);
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, healthy.state(), "the other site is untouched");
        assertEquals(tickAt(3, STEP), healthy.lastCompletedTick());
        assertAdvancesTo(healthy, 4L, STEP);
        assertAdvancesTo(restarted, 1L, STEP);
    }

    // 5. An advance cannot be reentered from inside itself

    @Test
    void shouldRejectAnAdvanceAskedForFromInsideAnAdvanceAndFailTheOuterOne() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        SiteProbe probe = new SiteProbe();
        List<IllegalStateException> rejections = new ArrayList<>();
        boolean[] fired = {false};
        // One shot only: even without the guard this must not recurse without end.
        WorkloadReadObserver reentrant = (room, tick) -> {
            probe.onWorkloadRead(room, tick);
            if (fired[0] || !room.equals(ROOM_B) || tick.index() != 2L) return;
            fired[0] = true;
            try {
                holder.get().step();
            } catch (IllegalStateException rejected) {
                rejections.add(rejected);
                throw rejected;
            }
        };
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        assertAdvancesTo(coordinator, 1L, STEP);
        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        // The nested call was rejected, and that rejection is what failed the outer attempt.
        assertEquals(1, rejections.size(), "the nested advance must be rejected exactly once");
        assertSame(rejections.getFirst(), thrown.getCause(), "the rejection is the direct cause");
        assertTrue(thrown.getCause().getMessage().contains("already advancing"),
                thrown.getCause().getMessage());

        // The outer attempt is diagnosed as what it was: a failure of ROOM-B while it was running.
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        SiteStepFailure failure = thrown.failure();
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, failure.phase());
        assertEquals(Optional.of(ROOM_B), failure.room());
        assertEquals(Optional.of(tickAt(2, STEP)), failure.targetTick());
        assertEquals(tickAt(1, STEP), failure.lastCompletedTick());
        assertEquals(List.of(ROOM_A), failure.completedRooms());
        assertEquals(List.of(ROOM_C), failure.pendingRooms());
        assertSame(failure, coordinator.lastFailure().orElseThrow());
        assertTrue(coordinator.lastRestartFailure().isEmpty(), "a rejected advance is not a restart");
        assertEquals(tickAt(1, STEP), coordinator.lastCompletedTick(), "the confirmed tick is untouched");

        // The nested call ran no room of its own, and ROOM-C never reached the second tick.
        assertEquals(List.of("ROOM-A@1", "ROOM-B@1", "ROOM-C@1", "ROOM-A@2", "ROOM-B@2"),
                probe.executions());
        assertEquals(0, probe.reads().getOrDefault("ROOM-C@2", 0), "ROOM-C was never visited");

        // Outside an advance the site rebuilds and runs again.
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        assertAdvancesTo(coordinator, 1L, STEP);
    }

    @Test
    void shouldLetTheOuterAdvanceFinishWhenTheObserverSwallowsTheRejection() {
        AtomicReference<DatacenterSiteCoordinator> holder = new AtomicReference<>();
        SiteProbe probe = new SiteProbe();
        List<IllegalStateException> rejections = new ArrayList<>();
        boolean[] fired = {false};
        WorkloadReadObserver reentrant = (room, tick) -> {
            probe.onWorkloadRead(room, tick);
            if (fired[0] || !room.equals(ROOM_B) || tick.index() != 2L) return;
            fired[0] = true;
            DatacenterSiteCoordinator site = holder.get();

            rejections.add(assertThrows(IllegalStateException.class, site::step));
            // Mid-advance the site is untouched: still active, still on the tick it confirmed.
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
            assertEquals(tickAt(1, STEP), site.lastCompletedTick());
            assertTrue(site.lastFailure().isEmpty(), "a rejected advance diagnoses nothing");
            assertTrue(site.lastRestartFailure().isEmpty());

            // The same protection still rejects a restart from this very read.
            rejections.add(assertThrows(IllegalStateException.class, site::restart));
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
            assertEquals(tickAt(1, STEP), site.lastCompletedTick());
            assertTrue(site.lastFailure().isEmpty());
            assertTrue(site.lastRestartFailure().isEmpty());
        };
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(threeRooms(), STEP, RoomSeedPolicy.of(1234L), reentrant);
        holder.set(coordinator);

        assertAdvancesTo(coordinator, 1L, STEP);
        assertAdvancesTo(coordinator, 2L, STEP);

        assertEquals(2, rejections.size(), "both nested calls were rejected");
        assertTrue(coordinator.lastFailure().isEmpty(), "swallowed, so the attempt simply finished");
        assertTrue(coordinator.lastRestartFailure().isEmpty());

        // No duplicated and no missing activity: one execution per room and tick, in declaration order.
        assertEquals(List.of("ROOM-A@1", "ROOM-B@1", "ROOM-C@1", "ROOM-A@2", "ROOM-B@2", "ROOM-C@2"),
                probe.executions());
        int servers = base().servers().size();
        for (String key : probe.executions()) assertEquals(servers, probe.reads().get(key), key);

        assertAdvancesTo(coordinator, 3L, STEP);
        coordinator.restart();
        assertReadyAtOrigin(coordinator, STEP);
        assertAdvancesTo(coordinator, 1L, STEP);
    }

    // 6. The restart diagnosis as a value

    @Test
    void shouldReadTheRestartDiagnosisByFieldAndRejectNullComponents() {
        SiteRestartFailure failure = new SiteRestartFailure(SiteRestartFailurePhase.ASSEMBLY,
                DatacenterSiteCoordinator.State.ACTIVE, tickAt(3, STEP),
                IllegalStateException.class, Optional.of("broken"));

        assertEquals(SiteRestartFailurePhase.ASSEMBLY, failure.phase());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, failure.previousState());
        assertEquals(tickAt(3, STEP), failure.lastCompletedTick());
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(Optional.of("broken"), failure.causeMessage());
        assertTrue(failure.describe().contains("ASSEMBLY"), failure.describe());

        SiteRestartFailure withoutMessage = new SiteRestartFailure(SiteRestartFailurePhase.VERIFICATION,
                DatacenterSiteCoordinator.State.READY, tickAt(0, STEP),
                IllegalStateException.class, Optional.empty());
        assertEquals(Optional.empty(), withoutMessage.causeMessage(), "absence is absence");
        assertNotEquals(failure, withoutMessage);

        assertThrows(NullPointerException.class, () -> new SiteRestartFailure(null,
                DatacenterSiteCoordinator.State.READY, tickAt(0, STEP),
                IllegalStateException.class, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteRestartFailure(
                SiteRestartFailurePhase.ASSEMBLY, null, tickAt(0, STEP),
                IllegalStateException.class, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteRestartFailure(
                SiteRestartFailurePhase.ASSEMBLY, DatacenterSiteCoordinator.State.READY, null,
                IllegalStateException.class, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteRestartFailure(
                SiteRestartFailurePhase.ASSEMBLY, DatacenterSiteCoordinator.State.READY, tickAt(0, STEP),
                null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new SiteRestartFailure(
                SiteRestartFailurePhase.ASSEMBLY, DatacenterSiteCoordinator.State.READY, tickAt(0, STEP),
                IllegalStateException.class, null));
    }
}

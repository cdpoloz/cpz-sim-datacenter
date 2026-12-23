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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The common guards of a targeted operation, and the resolution that follows them.
 *
 * <p>MS07a exposes one operation-shaped call, {@link DatacenterSiteCoordinator#resolveRoomTarget},
 * which does the two things every later operation starts with and then stops. That makes it the right
 * place to pin down what the guards admit and refuse, and to prove that getting as far as a resolved
 * room costs a site nothing: no sample read, no capture taken, no tick confirmed, no snapshot
 * replaced.
 *
 * <p>The four refusing conditions of D5 are reached as they really happen — a failed advance, a
 * closed site, a call from inside an advance and a call from inside a rebuild — using the two
 * internal observers, never by setting a field.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorOperationTargetTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode UNKNOWN = new RoomCode("ROOM-99");
    private static final SiteOperationKind ANY = SiteOperationKind.ROOM_COOLING_ENABLE;

    // Probes

    /** Counts effective workload reads, so a call that reads nothing can be proved to read nothing. */
    private static final class ReadProbe implements WorkloadReadObserver {

        private final Map<String, Integer> reads = new LinkedHashMap<>();

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(room.value() + "@" + tick.index(), 1, Integer::sum);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }

    /** Records the publication stages, and runs a prepared action inside one of them, exactly once. */
    private static final class StageProbe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();
        private final Runnable duringAssembly;
        private final Runnable duringRestart;
        private boolean fired;

        StageProbe() {
            this(null, null);
        }

        StageProbe(Runnable duringAssembly, Runnable duringRestart) {
            this.duringAssembly = duringAssembly;
            this.duringRestart = duringRestart;
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
            if (duringAssembly != null && !fired) {
                fired = true;
                duringAssembly.run();
            }
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            stages.add("restart:" + stage);
            if (duringRestart != null && !fired) {
                fired = true;
                duringRestart.run();
            }
        }

        List<String> stages() {
            return List.copyOf(stages);
        }
    }

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static DatacenterDefinition room(String roomCode) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    private static DatacenterSiteDefinition site(DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static SiteOperationRejection refusalOf(DatacenterSiteCoordinator coordinator, RoomCode room) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> coordinator.resolveRoomTarget(ANY, room)).rejection();
    }

    // 1. What the guards admit

    @Test
    void shouldResolveARoomOfAReadySiteBeforeTheFirstTick() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));

        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(ROOM_01, coordinator.resolveRoomTarget(ANY, ROOM_01),
                "a site at the origin is at rest and accepts an order for tick 1");
        assertEquals(ROOM_02, coordinator.resolveRoomTarget(ANY, ROOM_02));
    }

    @Test
    void shouldResolveARoomOfAnActiveSiteBetweenTicks() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        coordinator.step();

        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state());
        assertEquals(ROOM_01, coordinator.resolveRoomTarget(ANY, ROOM_01));
        coordinator.step();
        assertEquals(ROOM_02, coordinator.resolveRoomTarget(ANY, ROOM_02));
    }

    // 2. What the guards refuse

    @Test
    void shouldRefuseOnASiteThatFailedToAdvance() {
        RuntimeException cause = new IllegalStateException("assembly refused");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(1234L), new StageProbe(() -> {
                    throw cause;
                }, null));
        assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure diagnosis = coordinator.lastFailure().orElseThrow();

        SiteOperationRejection rejection = refusalOf(coordinator, ROOM_01);

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                "the reason is the site, which is how a caller knows no room was looked up");
        assertEquals(Optional.of(ROOM_01), rejection.room(),
                "and the room asked for is still reported, because that is what was asked for");
        assertTrue(rejection.unitCode().isEmpty(), "a room-only request names no entity");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertSame(diagnosis, coordinator.lastFailure().orElseThrow(), "no diagnosis was replaced");
    }

    @Test
    void shouldRefuseOnAClosedSite() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        coordinator.step();
        coordinator.close();

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, refusalOf(coordinator, ROOM_01).reason());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(),
                "closing is not a state of the site, and a refusal adds none");
    }

    @Test
    void shouldRefuseFromInsideAnAdvance() {
        AtomicReference<RuntimeException> seen = new AtomicReference<>();
        AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
        StageProbe stages = new StageProbe(() -> {
            try {
                self.get().resolveRoomTarget(ANY, ROOM_01);
            } catch (RuntimeException rejected) {
                seen.set(rejected);
            }
        }, null);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L), stages);
        self.set(coordinator);

        coordinator.step();

        SiteOperationRejectedException rejected = assertThrows(SiteOperationRejectedException.class,
                () -> {
                    throw seen.get();
                });
        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejected.rejection().reason());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(),
                "a swallowed rejection leaves the outer advance free to finish");
        assertEquals(1L, coordinator.lastCompletedTick().index());
    }

    @Test
    void shouldRefuseFromInsideARebuild() {
        AtomicReference<RuntimeException> seen = new AtomicReference<>();
        AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
        StageProbe stages = new StageProbe(null, () -> {
            try {
                self.get().resolveRoomTarget(ANY, ROOM_01);
            } catch (RuntimeException rejected) {
                seen.set(rejected);
            }
        });
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L), stages);

        self.set(coordinator);
        coordinator.restart();

        SiteOperationRejectedException rejected = assertThrows(SiteOperationRejectedException.class,
                () -> {
                    throw seen.get();
                });
        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejected.rejection().reason());
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(),
                "and the rebuild it was asked from still completed");
    }

    // 3. The guards run before the room is looked up

    @Test
    void shouldReportTheSiteAsTheReasonWithoutJudgingTheRoomWhenBothWouldRefuse() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        coordinator.close();

        SiteOperationRejection rejection = refusalOf(coordinator, UNKNOWN);

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                "an unusable site never reports whether the room exists");
        assertEquals(Optional.of(UNKNOWN), rejection.room(),
                "the code is echoed because it was asked for, which is not a claim that it exists:"
                        + " the reason, not the presence of the code, is what says so");
    }

    // 4. Resolving costs the site nothing

    @Test
    void shouldReadNoSampleAndTakeNoCaptureWhileResolving() {
        ReadProbe reads = new ReadProbe();
        StageProbe stages = new StageProbe();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L), reads, stages);
        coordinator.step();
        Map<String, Integer> readsAfterStep = reads.reads();
        List<String> stagesAfterStep = stages.stages();
        SimulationTick tick = coordinator.lastCompletedTick();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        for (int i = 0; i < 4; i++) {
            coordinator.resolveRoomTarget(ANY, ROOM_01);
            coordinator.resolveRoomTarget(ANY, ROOM_02);
            assertThrows(SiteOperationRejectedException.class,
                    () -> coordinator.resolveRoomTarget(ANY, UNKNOWN));
        }

        assertEquals(readsAfterStep, reads.reads(), "resolving reads no workload sample");
        assertEquals(stagesAfterStep, stages.stages(), "and reaches no publication stage");
        assertEquals(tick, coordinator.lastCompletedTick(), "and confirms no tick");
        assertSame(snapshot, coordinator.lastSnapshot().orElseThrow(), "and replaces no publication");
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state());
    }

    // 5. A refusal is not a state

    @Test
    void shouldGoOnAdvancingAfterARefusedRequest() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, refusalOf(coordinator, UNKNOWN).reason());
        assertEquals(SiteOperationReason.MISSING_ARGUMENT, refusalOf(coordinator, null).reason());
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(),
                "a refused request is not an attempt");
        assertTrue(coordinator.lastFailure().isEmpty(), "and leaves no diagnosis behind");

        assertEquals(1L, coordinator.step().index(), "the site advances exactly as it would have");
        assertEquals(ROOM_01, coordinator.resolveRoomTarget(ANY, ROOM_01));
    }

    // 6. Resolution follows the rebuild

    @Test
    void shouldResolveAgainstTheRebuiltSessionsAfterARestart() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site(room("ROOM-A"), room("ROOM-B")), STEP,
                        RoomSeedPolicy.of(1234L));
        RoomCode a = new RoomCode("ROOM-A");
        coordinator.step();

        coordinator.restart();

        assertEquals(a, coordinator.resolveRoomTarget(ANY, a),
                "no index outlives the sessions it described");
        assertEquals(List.of(a, new RoomCode("ROOM-B")), coordinator.roomCodes());
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
    }
}

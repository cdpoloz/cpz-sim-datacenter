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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The site's own history, under the coordinator that owns it.
 *
 * <p>Two things are asked of every failure here: that the history records nothing, and that it loses
 * nothing - not even the entries a confirmation would have pushed out of a full window. Failures are
 * induced through {@link SitePublicationObserver}, which is this package's internal seam and never an
 * extension point.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorHistoryTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_Z = new RoomCode("ROOM-Z");
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");

    /** Fails exactly one stage, once, and records the stages it saw. */
    private static final class Probe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();
        private final String failing;
        private final long failingTick;
        private final RuntimeException failure;
        private Runnable reentrant;
        private boolean fired;

        private Probe(String failing, long failingTick, RuntimeException failure) {
            this.failing = failing;
            this.failingTick = failingTick;
            this.failure = failure;
        }

        static Probe watching() {
            return new Probe(null, 0L, null);
        }

        static Probe failingHistory(long tick, RuntimeException failure) {
            return new Probe("history", tick, failure);
        }

        static Probe failingCapture(long tick, RuntimeException failure) {
            return new Probe("capture", tick, failure);
        }

        static Probe failingRestart(SiteRestartFailurePhase stage, RuntimeException failure) {
            return new Probe("restart:" + stage, 0L, failure);
        }

        Probe reentering(Runnable action) {
            this.reentrant = action;
            return this;
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
            if ("capture".equals(failing) && tick.index() == failingTick) fail();
        }

        @Override
        public void beforeHistoryRecord(SimulationTick tick) {
            stages.add("history@" + tick.index());
            if (reentrant != null) reentrant.run();
            if ("history".equals(failing) && tick.index() == failingTick) fail();
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            stages.add("restart:" + stage);
            if (("restart:" + stage).equals(failing)) fail();
        }

        private void fail() {
            if (fired) return;
            fired = true;
            throw failure;
        }

        List<String> stages() {
            return List.copyOf(stages);
        }
    }

    // What a healthy run records

    @Test
    void recordsEveryConfirmedTickAndNeverTickZero() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(4, 8));

        assertEquals(0L, coordinator.history().lastRecordedTickIndex());
        assertEquals(0, coordinator.history().reducedSize());
        assertTrue(coordinator.history().findPoint(0L).isEmpty());

        for (int tick = 0; tick < 5; tick++) coordinator.step();

        SiteHistoryView history = coordinator.history();
        assertEquals(5L, history.lastRecordedTickIndex());
        assertEquals(5, history.reducedSize());
        assertEquals(4, history.fullSize());
        assertTrue(history.findPoint(0L).isEmpty());
        assertEquals(1L, history.oldestReducedTickIndex().orElseThrow());
        assertEquals(2L, history.oldestFullTickIndex().orElseThrow());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L),
                history.siteSeries(SiteHistoryQuery.between(1L, 5L)).samples().stream()
                        .map(SiteHistorySample::tickIndex).toList());
        assertEquals(List.of(ROOM_Z, ROOM_A), history.identity().roomCodes());
    }

    @Test
    void publishesThePairAndItsHistoryInOneTransition() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(4, 8));

        SimulationTick confirmed = coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();

        assertEquals(confirmed.index(), coordinator.history().lastRecordedTickIndex());
        // The very object, not a copy of it: the full window shares the publication.
        assertSame(published, coordinator.history().findSnapshot(confirmed.index()).orElseThrow());
        assertEquals(confirmed.index(),
                coordinator.history().findPoint(confirmed.index()).orElseThrow().tickIndex());
    }

    @Test
    void keepsTheDefaultPolicyForACoordinatorThatAsksForNone() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(twoRooms(), STEP, RoomSeedPolicy.of(1234L));

        assertEquals(SiteHistoryPolicy.defaults(), coordinator.history().policy());
        coordinator.step();
        assertEquals(1, coordinator.history().reducedSize());
    }

    @Test
    void rotatesTheWindowsAsTheRunGoesOn() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(2, 3));

        for (int tick = 0; tick < 9; tick++) coordinator.step();

        assertEquals(3, coordinator.history().reducedSize());
        assertEquals(2, coordinator.history().fullSize());
        assertEquals(7L, coordinator.history().oldestReducedTickIndex().orElseThrow());
        assertEquals(8L, coordinator.history().oldestFullTickIndex().orElseThrow());
        assertTrue(coordinator.history().findSnapshot(7L).isEmpty());
        assertTrue(coordinator.history().findPoint(7L).isPresent());
    }

    // Failures before the tick is confirmed

    @Test
    void recordsNothingAndLosesNothingWhenTheHistoryRefusesTheCandidate() {
        IllegalStateException cause = new IllegalStateException("history refused tick 3");
        Probe probe = Probe.failingHistory(3L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(2, 2));
        coordinator.step();
        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        SiteSeriesPoint oldest = coordinator.history().findPoint(1L).orElseThrow();

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        assertSame(cause, thrown.getCause());
        assertEquals(SiteStepFailurePhase.HISTORY_RECORD, thrown.failure().phase());
        // Both rooms advanced and both were captured; the diagnosis says so and names no room.
        assertEquals(List.of(ROOM_Z, ROOM_A), thrown.failure().completedRooms());
        assertEquals(List.of(ROOM_Z, ROOM_A), thrown.failure().capturedRooms());
        assertEquals(List.of(), thrown.failure().pendingRooms());
        assertTrue(thrown.failure().room().isEmpty());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(2L, coordinator.lastCompletedTick().index());
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        // The window was full. The refused tick evicted nothing: tick 1 is still the oldest.
        assertEquals(2, coordinator.history().reducedSize());
        assertEquals(2L, coordinator.history().lastRecordedTickIndex());
        assertSame(oldest, coordinator.history().findPoint(1L).orElseThrow());
        assertTrue(coordinator.history().findPoint(3L).isEmpty());
        assertTrue(coordinator.history().findSnapshot(3L).isEmpty());
    }

    @Test
    void recordsNothingWhenACaptureFailsBeforeTheHistoryIsEverAsked() {
        IllegalStateException cause = new IllegalStateException("capture lost");
        Probe probe = Probe.failingCapture(2L, cause);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 4));
        coordinator.step();

        assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        assertEquals(1, coordinator.history().reducedSize());
        assertEquals(1L, coordinator.history().lastRecordedTickIndex());
        assertFalse(probe.stages().contains("history@2"), "the history was never offered tick 2");
    }

    @Test
    void readsTheSameHistoryHoweverOftenItIsAskedAndWhileTheSiteIsFailed() {
        Probe probe = Probe.failingHistory(2L, new IllegalStateException("no"));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 4));
        coordinator.step();
        assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteSeriesPoint first = coordinator.history().findPoint(1L).orElseThrow();

        for (int round = 0; round < 4; round++) {
            assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
            assertEquals(1, coordinator.history().reducedSize());
            assertSame(first, coordinator.history().findPoint(1L).orElseThrow());
            assertEquals(1, coordinator.history().siteSeries(SiteHistoryQuery.between(1L, 9L))
                    .samples().size());
            // A step rejected because the site failed is not an attempt and records nothing.
            assertThrows(IllegalStateException.class, coordinator::step);
        }
        assertEquals(1L, coordinator.history().lastRecordedTickIndex());
    }

    @Test
    void recordsNothingWhenAnAdvanceIsAttemptedFromInsideOne() {
        DatacenterSiteCoordinator[] holder = new DatacenterSiteCoordinator[1];
        Probe probe = Probe.watching().reentering(() -> {
            if (holder[0] != null) holder[0].step();
        });
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 4));
        holder[0] = coordinator;

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        assertTrue(thrown.getCause() instanceof IllegalStateException);
        assertTrue(thrown.getCause().getMessage().contains("already advancing"));
        assertEquals(SiteStepFailurePhase.HISTORY_RECORD, thrown.failure().phase());
        assertEquals(0, coordinator.history().reducedSize());
        assertEquals(0L, coordinator.history().lastRecordedTickIndex());
        assertTrue(coordinator.lastSnapshot().isEmpty());
    }

    @Test
    void survivesACauseWhoseMessageThrowsWhileTheHistoryIsBeingWritten() {
        RuntimeException hostile = new RuntimeException() {
            @Override
            public String getMessage() {
                throw new IllegalStateException("this message refuses to be read");
            }
        };
        Probe probe = Probe.failingHistory(1L, hostile);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 4));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        assertSame(hostile, thrown.getCause());
        assertEquals(SiteStepFailurePhase.HISTORY_RECORD, thrown.failure().phase());
        assertTrue(thrown.failure().causeMessage().isEmpty());
        assertEquals(0, coordinator.history().reducedSize());
        // The diagnosis is still readable, which is what a person needs here.
        assertTrue(thrown.failure().describe().contains("HISTORY_RECORD"));
    }

    // Restart

    @Test
    void opensAnEmptyHistoryOfANewRunAfterASuccessfulRestart() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(4, 8));
        for (int tick = 0; tick < 3; tick++) coordinator.step();
        SiteHistoryView before = coordinator.history();
        DatacenterSiteSnapshot keptByTheCaller = coordinator.lastSnapshot().orElseThrow();
        String firstRunId = before.identity().runId();

        coordinator.restart();

        SiteHistoryView after = coordinator.history();
        assertNotSame(before, after);
        assertNotEquals(firstRunId, after.identity().runId());
        assertEquals(0, after.reducedSize());
        assertEquals(0, after.fullSize());
        assertEquals(0L, after.lastRecordedTickIndex());
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertTrue(coordinator.lastSnapshot().isEmpty());
        // The first tick of the new run is 1 again, and it goes into the new history.
        assertEquals(1L, coordinator.step().index());
        assertEquals(1, after.reducedSize());
        assertEquals(1L, after.findPoint(1L).orElseThrow().tickIndex());
        assertEquals(after.identity().runId(), after.findPoint(1L).orElseThrow().runId());
        // What the caller kept before the restart still describes its own step.
        assertEquals(3L, keptByTheCaller.tick().index());
        assertEquals(2, keptByTheCaller.rooms().size());
        // The view taken before the restart goes on describing the run it came from.
        assertEquals(3, before.reducedSize());
        assertEquals(firstRunId, before.identity().runId());
    }

    @Test
    void keepsThePreviousHistoryWhenARestartFailsAtEveryStage() {
        for (SiteRestartFailurePhase stage : SiteRestartFailurePhase.values()) {
            IllegalStateException cause = new IllegalStateException("restart broke at " + stage);
            Probe probe = Probe.failingRestart(stage, cause);
            DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                    RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 8));
            coordinator.step();
            coordinator.step();
            SiteHistoryView before = coordinator.history();
            String runId = before.identity().runId();
            SiteSeriesPoint first = before.findPoint(1L).orElseThrow();

            IllegalStateException thrown =
                    assertThrows(IllegalStateException.class, coordinator::restart);

            assertSame(cause, thrown, stage.name());
            assertEquals(stage, coordinator.lastRestartFailure().orElseThrow().phase(), stage.name());
            assertSame(before, coordinator.history(), stage.name());
            assertEquals(runId, coordinator.history().identity().runId(), stage.name());
            assertEquals(2, coordinator.history().reducedSize(), stage.name());
            assertSame(first, coordinator.history().findPoint(1L).orElseThrow(), stage.name());
            assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state(), stage.name());
            assertTrue(probe.stages().contains("restart:" + stage), stage.name());
        }
    }

    @Test
    void reopensTheHistoryOnlyAfterTheSessionsAreAssembledAndVerified() {
        Probe probe = Probe.failingRestart(SiteRestartFailurePhase.HISTORY_PREPARATION,
                new IllegalStateException("no room for a new history"));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 8));
        coordinator.step();

        assertThrows(IllegalStateException.class, coordinator::restart);

        assertEquals(List.of("restart:ASSEMBLY", "restart:VERIFICATION", "restart:HISTORY_PREPARATION"),
                probe.stages().stream().filter(stage -> stage.startsWith("restart:")).toList());
        // Everything is still the old run, sessions included: the site did not half-restart.
        assertEquals(1, coordinator.history().reducedSize());
        assertEquals(1L, coordinator.lastCompletedTick().index());
    }

    @Test
    void restartsFromEveryStateAndAlwaysWithAnEmptyHistory() {
        // READY
        DatacenterSiteCoordinator ready = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(4, 8));
        ready.restart();
        assertEquals(0, ready.history().reducedSize());
        assertEquals(DatacenterSiteCoordinator.State.READY, ready.state());

        // ACTIVE
        DatacenterSiteCoordinator active = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), new SiteHistoryPolicy(4, 8));
        active.step();
        active.step();
        active.restart();
        assertEquals(0, active.history().reducedSize());
        assertEquals(1L, active.step().index());

        // FAILED
        Probe probe = Probe.failingHistory(2L, new IllegalStateException("broken"));
        DatacenterSiteCoordinator failed = new DatacenterSiteCoordinator(twoRooms(), STEP,
                RoomSeedPolicy.of(1234L), probe, new SiteHistoryPolicy(4, 8));
        failed.step();
        assertThrows(DatacenterSiteCoordinationException.class, failed::step);
        assertEquals(DatacenterSiteCoordinator.State.FAILED, failed.state());
        failed.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, failed.state());
        assertEquals(0, failed.history().reducedSize());
        assertTrue(failed.lastFailure().isEmpty());
        assertEquals(1L, failed.step().index());
        assertEquals(1, failed.history().reducedSize());
    }

    @Test
    void carriesTheHistoryPolicyAcrossARestart() {
        SiteHistoryPolicy policy = new SiteHistoryPolicy(2, 5);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(twoRooms(), STEP, RoomSeedPolicy.of(1234L), policy);
        coordinator.step();

        coordinator.restart();

        assertEquals(policy, coordinator.history().policy());
        for (int tick = 0; tick < 7; tick++) coordinator.step();
        assertEquals(5, coordinator.history().reducedSize());
        assertEquals(2, coordinator.history().fullSize());
    }

    // Fixtures

    private static DatacenterSiteDefinition twoRooms() {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : List.of("ROOM-Z", "ROOM-A"))
            rooms.add(new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                    new DatacenterLayoutDefinition(new RoomDefinition(code, "Room " + code),
                            base.layout().hotAisles(), base.layout().racks()),
                    base.serverModels(), base.servers(), base.temperature(), base.health(),
                    base.cooling(), base.dataInputMode(), base.powerInputGranularity(),
                    base.temperatureInputGranularity(), base.roomAirTemperature(), base.rackCooling(),
                    base.alertPolicy())));
        return new DatacenterSiteDefinition("History site", rooms);
    }
}

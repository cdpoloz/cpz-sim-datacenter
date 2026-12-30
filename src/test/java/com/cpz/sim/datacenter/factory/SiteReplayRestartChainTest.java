package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Restarting a run that replays, from every state it can be in, and what each rebuild is worth.
 *
 * <p>A restart is a reconstruction from the definition, the step, the seed policy and the
 * observations already in memory. So the question each of these asks is the same one twice over:
 * is the rebuilt run the run the definition describes, and is it a <b>different</b> run from the
 * one it replaced? Both matter. If it were not the same run, a restart would silently change the
 * scenario; if it were not a different one, the ticks of two runs could be confused for each other.
 *
 * @author CPZ
 */
class SiteReplayRestartChainTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final Duration STEP = Duration.ofSeconds(1);
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");
    private static final String ROOM_UNIT = "SUPPLY-01";
    private static final int POINTS = 4;

    private record Room(DatacenterDefinition definition, Path workbook, ReplayRoomSource source) { }

    private Room replayed(String code) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code, 20,
                ScenarioCatalog.OFFSETS_3S, START, START.plusSeconds(12), rows -> { });
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, workbook, new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, workbook,
                new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"),
                ScenarioCatalog.HOLD_3S));
    }

    private static DatacenterSiteCoordinator coordinator(Room room) {
        return new DatacenterSiteCoordinator(
                new DatacenterSiteDefinition("Site",
                        List.of(new RoomScopedDatacenterDefinition(room.definition()))),
                STEP, RoomSeedPolicy.of(SEED),
                SiteDatasetPlan.of(START, POINTS, STEP,
                        List.of(new SiteDatasetPlan.RoomEntry(ROOM_01, room.source()))));
    }

    /** The whole run, rendered: what a rebuilt run has to reproduce exactly. */
    private static List<String> drive(DatacenterSiteCoordinator site) {
        List<String> dumps = new ArrayList<>();
        for (int point = 1; point <= POINTS; point++) {
            site.step();
            dumps.add(StepSnapshotDump.of(
                    site.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow()));
        }
        return dumps;
    }

    /**
     * Restarting from every state a replaying run reaches, with the workbooks already deleted.
     *
     * <p>The copies are removed after the import on purpose: everything from here on has to come
     * out of memory, so a rebuild that reopened a file would fail rather than quietly succeed.
     */
    @Test
    void aRunIsRebuiltFromMemoryFromReadyFromPartwayAndFromItsNormalEnd() throws IOException {
        Room room = replayed("ROOM-01");
        try (DatacenterSiteCoordinator site = coordinator(room)) {
            // Nothing is read from disk after preparation, so the workbook may go.
            Files.delete(room.workbook());
            assertFalse(Files.exists(room.workbook()));

            // From READY: a rebuild before anything has been confirmed.
            site.restart();
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            List<String> reference = drive(site);
            assertTrue(site.planCompleted());

            // From a normal end.
            site.restart();
            assertFalse(site.planCompleted(), "a rebuilt run has confirmed nothing");
            assertEquals(reference, drive(site), "the run after a restart from its end");

            // From partway through.
            site.restart();
            site.step();
            site.step();
            site.restart();
            assertEquals(reference, drive(site), "the run after a restart from partway");
        }
    }

    /** Every rebuild is a new run, and the ticks of two runs can never be confused. */
    @Test
    void chainedRestartsMintANewRunIdEveryTimeAndKeepTheSameResults() throws IOException {
        Room room = replayed("ROOM-01");
        Set<String> runIds = new LinkedHashSet<>();
        List<String> reference;
        try (DatacenterSiteCoordinator site = coordinator(room)) {
            runIds.add(site.history().identity().runId());
            reference = drive(site);

            for (int round = 0; round < 4; round++) {
                site.restart();
                String runId = site.history().identity().runId();
                assertTrue(runIds.add(runId), "run " + runId + " was minted twice");
                // An empty history belonging to the new run, at the origin.
                assertEquals(0, site.history().fullSize());
                assertEquals(0L, site.lastCompletedTick().index());
                assertEquals(reference, drive(site), "round " + round);
            }
        }
        assertEquals(5, runIds.size(), "five runs, five identities");
    }

    /**
     * A rebuilt run equals a coordinator built fresh from the same definition and seeds.
     *
     * <p>Two different objects, built two different ways, with no state in common: one has replayed
     * the whole plan twice already, the other has never run. The definition, the step and the seed
     * policy are the only things they share, and they are what a restart is defined to rebuild
     * from — so the two must agree tick for tick, and differ only in which run they are.
     */
    @Test
    void aRebuiltRunIsTheRunAFreshCoordinatorWouldBeExceptForItsIdentity() throws IOException {
        Room room = replayed("ROOM-01");
        List<String> rebuilt;
        String rebuiltRunId;
        try (DatacenterSiteCoordinator site = coordinator(room)) {
            drive(site);
            site.restart();
            rebuiltRunId = site.history().identity().runId();
            rebuilt = drive(site);
        }

        List<String> fresh;
        String freshRunId;
        try (DatacenterSiteCoordinator other = coordinator(room)) {
            freshRunId = other.history().identity().runId();
            fresh = drive(other);
        }

        assertEquals(fresh, rebuilt, "same definition, same seeds, same run");
        assertNotEquals(freshRunId, rebuiltRunId, "but never the same run identity");
    }

    /** No order and no pending request survives a rebuild, including after a normal end. */
    @Test
    void noInterventionOfTheFinishedRunSurvivesItsRebuild() throws IOException {
        Room room = replayed("ROOM-01");
        try (DatacenterSiteCoordinator site = coordinator(room)) {
            List<String> untouched = drive(site);
            site.restart();

            // Intervene, run to the end, and check the intervention really changed something.
            site.setRoomCoolingUnitEnabled(ROOM_01, ROOM_UNIT, false);
            site.powerOffServer(ROOM_01, SERVER);
            List<String> intervened = drive(site);
            assertNotEquals(untouched, intervened, "the orders must really have changed the run");

            // Rebuild: the orders are gone with the sessions that held them.
            site.restart();
            assertEquals(untouched, drive(site),
                    "a rebuild restores the definition's own states, not the operator's");
        }
    }

    /**
     * A rebuild that cannot be completed leaves the run that was there exactly as it was.
     *
     * <p>Forced by asking for the rebuild from inside the advance that is running, which is the one
     * moment a restart cannot be honoured: the candidate sessions would be half-prepared while the
     * old ones are still in place.
     */
    @Test
    void aRefusedRebuildLeavesThePreviousRunUntouched() throws IOException {
        Room room = replayed("ROOM-01");
        DatacenterSiteDefinition definition = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(room.definition())));
        java.util.concurrent.atomic.AtomicReference<DatacenterSiteCoordinator> self =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<RuntimeException> seen =
                new java.util.concurrent.atomic.AtomicReference<>();

        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(definition, STEP,
                RoomSeedPolicy.of(SEED),
                SiteDatasetPlan.of(START, POINTS, STEP,
                        List.of(new SiteDatasetPlan.RoomEntry(ROOM_01, room.source()))),
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled(),
                new SitePublicationObserver() {
                    @Override
                    public void beforeAssembly(com.cpz.sim.foundation.time.SimulationTick tick) {
                        if (seen.get() != null) return;
                        try {
                            self.get().restart();
                        } catch (RuntimeException refused) {
                            seen.set(refused);
                        }
                    }
                }, SiteOperationObserver.NONE)) {
            self.set(site);
            site.step();

            assertTrue(seen.get() instanceof IllegalStateException,
                    "a restart from inside an advance is refused: " + seen.get());
            // The advance that was running finished normally, and the run is the one it was.
            assertEquals(1L, site.lastCompletedTick().index());
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
            assertTrue(site.lastRestartFailure().isEmpty(),
                    "a refusal is not an attempt and records no diagnosis");
            String runId = site.history().identity().runId();

            for (int point = 2; point <= POINTS; point++) site.step();
            assertTrue(site.planCompleted());
            assertEquals(runId, site.history().identity().runId(),
                    "the refused rebuild never opened a run of its own");
        }
    }

    /** A plan that has finished can still be restarted, and the rebuilt run accepts orders again. */
    @Test
    void aFinishedPlanCanStillBeRestartedAndThenOperated() throws IOException {
        Room room = replayed("ROOM-01");
        try (DatacenterSiteCoordinator site = coordinator(room)) {
            drive(site);
            assertTrue(site.planCompleted());
            // While finished, an order is refused - that is MS09d.1.
            assertThrows(SiteOperationRejectedException.class,
                    () -> site.powerOffServer(ROOM_01, SERVER));

            site.restart();
            assertFalse(site.planCompleted());
            // And now it is accepted again, taking effect on tick 1 of the new run.
            site.powerOffServer(ROOM_01, SERVER);
            site.step();
            assertEquals(0.0, site.trace(ROOM_01, SERVER, 1).orElseThrow().resultPowerWatts());
        }
    }
}

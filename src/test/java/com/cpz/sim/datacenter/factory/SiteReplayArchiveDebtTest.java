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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A replaying run whose archive fails exactly when the last point is confirmed.
 *
 * <p>Two things that are easy to confuse meet here, and the whole point is that they stay apart.
 * The <b>plan</b> is complete — {@code N} ticks confirmed, {@code planCompleted()} true, no further
 * tick possible — while the <b>archive</b> owes the device a publication it could not write. The
 * site is therefore finished and in debt at the same time, and it is still {@code ACTIVE}: an
 * archive failure is not a coordination failure and does not stop the site, it stops the disk.
 *
 * <p>The boundary is real rather than assumed. With a period of two seconds and a step of one,
 * period {@code 0} holds ticks {@code 1} and {@code 2}; tick {@code 3} is the first tick of period
 * {@code 1}, which is what makes the writer publish period {@code 0} — so with {@code N = 3} the
 * <b>first write of the run happens on the confirmation of its last point</b>. Verified by running
 * it unobstructed first: the durable prefix then settles at {@code 2}, never {@code 3}, because
 * tick {@code 3} is still inside the open period.
 *
 * <p>The obstacle is a plain file standing where the run's directory has to be created. It is
 * deterministic, it is the harness's own temporary directory, and removing it clears the failure —
 * no sleep, no timing and nothing shared with another test.
 *
 * @author CPZ
 */
class SiteReplayArchiveDebtTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final Duration STEP = Duration.ofSeconds(1);
    /** Two seconds, so period 0 holds ticks 1 and 2 and tick 3 opens period 1. */
    private static final Duration PERIOD = Duration.ofSeconds(2);
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final int POINTS = 3;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final List<RoomCode> ROOMS = List.of(ROOM_01, ROOM_02);

    private static final String ROOM_UNIT = "SUPPLY-01";
    private static final String RACK_UNIT = "RACK-COOLING-C01-R01";
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");

    // ------------------------------------------------------------------ fixtures

    /** Two replayed rooms sampled every second, enough for the three points of the grid. */
    private DatacenterSiteCoordinator replayingSite(Path root) throws IOException {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (RoomCode room : ROOMS) {
            String code = room.value();
            DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code,
                    DatacenterDataInputMode.UTILIZATION_DRIVEN);
            CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code,
                    20, List.of(0, 1, 2), START, START.plusSeconds(3), rows -> { });
            Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                    temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
            scoped.add(new RoomScopedDatacenterDefinition(definition));
            entries.add(new SiteDatasetPlan.RoomEntry(room, new ReplayRoomSource(
                    DatacenterDataInputMode.UTILIZATION_DRIVEN, workbook,
                    new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"),
                    Duration.ofSeconds(2))));
        }
        return new DatacenterSiteCoordinator(new DatacenterSiteDefinition("Site", scoped), STEP,
                RoomSeedPolicy.of(SEED), SiteDatasetPlan.of(START, POINTS, STEP, entries),
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD),
                SitePublicationObserver.NONE, SiteOperationObserver.NONE);
    }

    /** A plain file where the run's directory must go, so creating it cannot succeed. */
    private static Path block(Path root, String runId) throws IOException {
        Path obstacle = root.resolve(SiteArchiveLayout.encode(runId, "runId"));
        Files.write(obstacle, "not a directory".getBytes(StandardCharsets.UTF_8));
        return obstacle;
    }

    // ------------------------------------------------------------------ the boundary itself

    /**
     * Unobstructed, the first write really does land on the confirmation of the last point.
     *
     * <p>This is what makes the rest of the class mean what it says: if period {@code 0} were
     * published earlier, obstructing the archive would be testing some other moment.
     *
     * <p><b>Every figure it asserts is a settled one.</b> The durable prefix is moved by a
     * background thread, so a reading taken while that thread is free to run says how far it
     * happens to have got, not what the site guarantees. There are exactly two kinds of moment
     * where the number is a fact rather than a race:
     *
     * <ul>
     *   <li>while the period a tick belongs to is still <b>open</b> — nothing of it can be on the
     *       device however far the writer has run, so {@code 0} holds unconditionally;</li>
     *   <li>immediately after {@link DatacenterSiteCoordinator#drainArchive()}, which returns only
     *       once the writer has nothing left to do.</li>
     * </ul>
     *
     * <p>Between confirming the third point and draining there is no such moment, and this test
     * deliberately asserts nothing there. An earlier version of it required {@code 0} after
     * <em>every</em> step, the third included. That was a race: the third tick is exactly what
     * makes period {@code 0} publishable, so the writer may legitimately have moved the prefix to
     * {@code 2} before the owner looks. It passed only because the writer usually had not got
     * there yet; draining before the same assertion turns it red with
     * {@code expected: <0> but was: <2>}.
     */
    @Test
    void theFirstWriteOfThisRunLandsOnItsLastPoint() throws IOException {
        Path root = Files.createDirectories(temporary.resolve("clean-" + System.nanoTime()));
        String runId;
        try (DatacenterSiteCoordinator site = replayingSite(root)) {
            runId = site.history().identity().runId();

            // Points 1 and 2 are both inside period 0, which stays open: nothing of them can have
            // reached the device, whatever the writer is doing.
            assertEquals(1L, site.step().index());
            assertEquals(0L, site.lastDurableTickIndex(), "point 1 is inside the open period");
            assertEquals(2L, site.step().index());
            assertEquals(0L, site.lastDurableTickIndex(), "point 2 is inside the open period");

            // Drained, so the writer has nothing outstanding and the figure is settled rather than
            // caught in flight. Still zero, and that is the boundary this test exists to show: the
            // period is full but not closed, and closing it takes a tick of the next one.
            site.drainArchive();
            assertEquals(0, site.pendingArchiveCount(), "the writer has nothing outstanding");
            assertEquals(0L, site.lastDurableTickIndex(),
                    "period 0 is full but not closed: no tick of period 1 has arrived");

            // The third point opens period 1, which is what publishes period 0. Nothing is
            // asserted about the prefix between here and the drain below: the writer is free to
            // run, so any value read there would be a fact about its timing, not about the site.
            assertEquals(3L, site.step().index());
            assertTrue(site.planCompleted(), "the plan is complete at its last point");
            assertEquals(3L, site.lastCompletedTick().index());

            site.drainArchive();
            assertEquals(0, site.pendingArchiveCount());
            assertTrue(site.lastArchiveFailure().isEmpty(), "nothing failed");
            // Ticks 1 and 2 are period 0 and are down; tick 3 is in the open period and is not.
            assertEquals(2L, site.lastDurableTickIndex(),
                    "a prefix, not a high-water mark: the open period is not on the device");
            assertEquals(3L, site.lastCompletedTick().index(), "draining advances nothing");
        }
        // The close publishes the partial period, so the whole run is on disk afterwards.
        assertContinuousOnDisk(root, runId);
    }

    // ------------------------------------------------------------------ finished and in debt

    @Test
    void aFinishedPlanWithAnUnwritableArchiveIsStillActiveAndRefusesWorkForTheRightReason()
            throws IOException {
        Path root = Files.createDirectories(temporary.resolve("debt-" + System.nanoTime()));
        // Kept outside the block so the run can be read back by the same identifier it was
        // blocked under, once the debt has been settled and the site closed.
        String runId;
        try (DatacenterSiteCoordinator site = replayingSite(root)) {
            runId = site.history().identity().runId();
            Path obstacle = block(root, runId);

            // Every point confirms: the archive writes behind the owner and fails behind it too.
            for (int point = 1; point <= POINTS; point++)
                assertEquals(point, site.step().index());
            assertTrue(site.planCompleted(), "the plan is complete");
            assertEquals(POINTS, site.lastCompletedTick().index());

            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
            String dump = StepSnapshotDump.of(published.findRoom(ROOM_01).orElseThrow());
            SiteDatasetTrace trace = site.trace(ROOM_01, SERVER, POINTS).orElseThrow();
            int historySize = site.history().fullSize();

            // The debt surfaces at a barrier, and names the tick it failed on.
            SiteArchiveException failed = assertThrows(SiteArchiveException.class,
                    site::drainArchive);
            assertTrue(failed.getMessage().contains("tick " + POINTS),
                    "the diagnosis names the last point: " + failed.getMessage());
            assertTrue(site.lastArchiveFailure().isPresent(), "an archive diagnosis is kept");
            assertEquals(0L, site.lastDurableTickIndex(), "nothing reached the device");
            assertTrue(site.pendingArchiveCount() > 0, "and the publication is still owed");

            // An archive failure is not a coordination failure.
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state(),
                    "the disk stopped, not the site");
            assertTrue(site.lastFailure().isEmpty(), "no advance diagnosis");
            assertTrue(site.lastRestartFailure().isEmpty());
            assertTrue(site.lastOperationFailure().isEmpty());

            SiteArchiveFailure diagnosis = site.lastArchiveFailure().orElseThrow();

            // While the debt is open: step still refuses for the end of the plan, and the five
            // orders still refuse for the site not being operable. Neither reason is replaced by
            // the archive's, and neither attempt touches anything.
            for (int attempt = 0; attempt < 3; attempt++) {
                assertThrows(IllegalStateException.class, site::step,
                        "the plan is over, which is why step refuses");
                for (SiteOperationMatrix order
                        : SiteOperationMatrix.all(ROOM_UNIT, RACK_UNIT, SERVER)) {
                    SiteOperationRejection rejection = assertThrows(
                            SiteOperationRejectedException.class,
                            () -> order.run(site, ROOM_01), order.name()).rejection();
                    assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                            order.name());
                }
                assertSame(diagnosis, site.lastArchiveFailure().orElseThrow(),
                        "the archive diagnosis is not replaced by a refusal");
                assertEquals(POINTS, site.lastCompletedTick().index());
                assertSame(published, site.lastSnapshot().orElseThrow());
                assertEquals(dump, StepSnapshotDump.of(
                        site.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow()));
                assertEquals(trace, site.trace(ROOM_01, SERVER, POINTS).orElseThrow());
                assertEquals(historySize, site.history().fullSize());
                assertTrue(site.lastFailure().isEmpty());
            }

            // Retrying while the obstacle is there fails again and keeps everything.
            assertTrue(site.retryArchive(), "there was a failure to retry");
            assertThrows(SiteArchiveException.class, site::drainArchive);
            assertEquals(0L, site.lastDurableTickIndex());
            assertTrue(site.pendingArchiveCount() > 0, "nothing was dropped");

            // A close with the debt still open does not finish.
            assertThrows(SiteArchiveException.class, site::close);
            assertTrue(site.lastArchiveFailure().isPresent(), "and says so where it can be seen");

            // Clear the obstacle and settle the debt. The writer has been joined by the failed
            // close, so this is the "after close" variant: the retry finishes the work on the
            // calling thread.
            Files.delete(obstacle);
            assertTrue(site.retryArchive());
            site.close();
            assertEquals(POINTS, site.lastDurableTickIndex(),
                    "the whole run is on the device once the obstacle is gone");
            assertEquals(0, site.pendingArchiveCount(), "no debt is abandoned");

            // Closing again changes nothing, as a close must.
            site.close();
            assertEquals(POINTS, site.lastDurableTickIndex());
            assertEquals(0, site.pendingArchiveCount());
        }

        // And what the run owed is really on the device: both rooms, the complete period and the
        // partial one, ticks 1..N once each. A settled debt that left a hole would be worse than
        // one that was still open, because nothing would be saying so.
        assertContinuousOnDisk(root, runId);
    }

    /** The same debt settled while the writer thread is still there to pick the work up. */
    @Test
    void theDebtIsAlsoSettledWithTheWriterStillRunning() throws IOException {
        Path root = Files.createDirectories(temporary.resolve("alive-" + System.nanoTime()));
        String runId;
        try (DatacenterSiteCoordinator site = replayingSite(root)) {
            runId = site.history().identity().runId();
            Path obstacle = block(root, runId);
            for (int point = 1; point <= POINTS; point++) site.step();
            assertThrows(SiteArchiveException.class, site::drainArchive);

            // No close yet, so the writer is parked on its condition rather than gone.
            Files.delete(obstacle);
            assertTrue(site.retryArchive(), "there was a failure to retry");
            site.drainArchive();
            assertEquals(2L, site.lastDurableTickIndex(),
                    "period 0 is down; tick 3 is still in the open period");
            assertEquals(0, site.pendingArchiveCount());
            assertTrue(site.lastArchiveFailure().isEmpty(), "the failure is resolved");

            // And the plan is still over, with its own reason, untouched by any of this.
            assertTrue(site.planCompleted());
            assertThrows(IllegalStateException.class, site::step);
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
        }
        assertContinuousOnDisk(root, runId);
    }

    // ------------------------------------------------------------------ what reached the disk

    /**
     * Reads the run back and requires ticks {@code 1..N} of every room, once each.
     *
     * @param root the archive destination
     * @param runId the run to read
     */
    private static void assertContinuousOnDisk(Path root, String runId) {
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(runId), reader.runs(), "one run, the one that was written");
        assertTrue(reader.hasRunConfiguration(runId),
                "nothing of a run is durable until its configuration is");
        assertEquals(ROOMS, reader.rooms(runId));

        for (RoomCode room : ROOMS) {
            List<Long> periods = reader.periods(runId, room);
            assertEquals(List.of(0L, 1L), periods, room.value() + " wrote both periods");

            List<Long> ticks = new ArrayList<>();
            for (long period : periods) {
                SiteArchiveUnit unit = reader.read(runId, room, period);
                assertEquals(room, unit.room(), "a unit carries its own room");
                for (long tick = unit.firstTickIndex(); tick <= unit.lastTickIndex(); tick++)
                    ticks.add(tick);
                assertEquals(unit.lastTickIndex() - unit.firstTickIndex() + 1, unit.tickCount(),
                        room.value() + " period " + period + " has no hole inside it");
            }
            // One continuous run of ticks from 1 to N: no loss, no duplicate, no gap.
            assertEquals(List.of(1L, 2L, 3L), ticks, room.value() + " holds ticks 1..N once each");
        }

        // Period 0 is whole, period 1 is the partial one the close published.
        assertTrue(reader.read(runId, ROOM_01, 0L).complete(), "two seconds of a two-second period");
        assertFalse(reader.read(runId, ROOM_01, 1L).complete(), "one second is not two");
    }
}

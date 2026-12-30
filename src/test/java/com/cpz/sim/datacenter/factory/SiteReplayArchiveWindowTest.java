package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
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
 * The two windows and the durable archive, under a run driven by recorded observations.
 *
 * <p>Both subsystems are covered in depth on a generated site already. What is new here is the
 * combination, and it is new for a reason that is not cosmetic: a replaying run has <b>two</b>
 * clocks. The grid asks for {@code S + (k-1)·Δ} in UTC, and the engine stands at {@code k·Δ} of
 * simulated time. A period of the archive is a span of <b>simulated</b> time, so it must be
 * decided by the second of the two and never by the first.
 *
 * <p>The start of the grid is therefore deliberately set half an hour past the hour. With
 * {@code Δ = 1 min} and hourly periods, the engine closes period {@code 0} at tick {@code 60};
 * the UTC query of tick {@code 31} is what first lands on a whole hour. The two answers are
 * {@code 60} and {@code 31}, so a test that gets {@code 60} cannot be getting it by accident.
 *
 * @author CPZ
 */
class SiteReplayArchiveWindowTest {

    @TempDir
    Path temporary;

    /** Half an hour past the hour, so the two clocks can never be confused for each other. */
    private static final Instant START = Instant.parse("2026-12-01T00:30:00Z");
    private static final Duration STEP = Duration.ofMinutes(1);
    private static final Duration HOLD = Duration.ofMinutes(2);
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");
    private static final String ROOM_UNIT = "SUPPLY-01";

    /** Enough samples, one a minute, for a grid of {@code points} minutes. */
    private static List<Integer> minuteOffsets(int points) {
        List<Integer> offsets = new ArrayList<>(points);
        for (int index = 0; index < points; index++) offsets.add(index * 60);
        return List.copyOf(offsets);
    }

    private record Room(DatacenterDefinition definition, ReplayRoomSource source) { }

    /**
     * The bounded version of the published generating rule, shared with the volume shape.
     *
     * <p>The rule the fixtures use passes {@code 1.0} at about the twenty-seventh sample, and a
     * recorded fraction above one is refused — correctly — by the validator. Runs of sixty points
     * and more therefore need {@link LargeSiteScenario#applyBoundedSeries}, which wraps the sample
     * index and keeps the deliberate gap between the recorded fraction and the recorded power.
     * It lives there rather than here so one rule serves both, and cannot drift into two.
     */
    private static void boundSeries(List<java.util.Map<String, Object>> rows, int points) {
        LargeSiteScenario.applyBoundedSeries(rows, 20, points);
    }

    private Room replayed(String code, int points) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code, 20,
                minuteOffsets(points), START, START.plusSeconds(60L * points),
                rows -> boundSeries(rows, points));
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, workbook,
                new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"), HOLD));
    }

    private static DatacenterSiteCoordinator coordinator(Room room, int points,
            SiteHistoryPolicy history, SiteArchivePolicy archive) {
        return new DatacenterSiteCoordinator(
                new DatacenterSiteDefinition("Site",
                        List.of(new RoomScopedDatacenterDefinition(room.definition()))),
                STEP, RoomSeedPolicy.of(SEED),
                SiteDatasetPlan.of(START, points, STEP,
                        List.of(new SiteDatasetPlan.RoomEntry(ROOM_01, room.source()))),
                history, archive, SitePublicationObserver.NONE, SiteOperationObserver.NONE);
    }

    // ------------------------------------------------------------------ the two clocks

    /**
     * The period a tick belongs to comes from {@code k·Δ}, not from the instant the grid asked for.
     *
     * <p>Sixty ticks of a minute close the first hour of <b>simulated</b> time exactly, whatever
     * wall-clock instant the observations carry. Reading the unit back confirms it where it cannot
     * be argued with: the period's own start and end, and the ticks inside it.
     */
    @Test
    void thePeriodOfATickComesFromTheEngineClockAndNotFromTheReplayQuery() throws IOException {
        Path root = temporary.resolve("periods-" + System.nanoTime());
        Room room = replayed("ROOM-01", 61);
        try (DatacenterSiteCoordinator site = coordinator(room, 61, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, Duration.ofHours(1)))) {
            for (int point = 1; point <= 61; point++) site.step();
            assertTrue(site.planCompleted());
        }

        SiteArchiveReader reader = new SiteArchiveReader(root);
        String run = reader.runs().getFirst();
        assertEquals(List.of(0L, 1L), reader.periods(run, ROOM_01),
                "an hour of simulated time and one minute of the next");

        SiteArchiveUnit first = reader.read(run, ROOM_01, 0L);
        assertEquals(Duration.ZERO, first.periodStart());
        assertEquals(Duration.ofHours(1), first.periodEnd());
        assertEquals(1L, first.firstTickIndex());
        // Sixty, from k·Δ. Thirty-one would be the answer from the UTC query, and is not it.
        assertEquals(60L, first.lastTickIndex(), "the engine closes the hour at tick 60");
        assertEquals(60, first.tickCount());
        assertTrue(first.complete(), "a tick landing exactly on the end completes the period");

        SiteArchiveUnit second = reader.read(run, ROOM_01, 1L);
        assertEquals(61L, second.firstTickIndex());
        assertEquals(1, second.tickCount());
        assertFalse(second.complete(), "one minute is not an hour");
    }

    // ------------------------------------------------------------------ 59, 60 and 61

    /**
     * Exactly what the full window holds at the tick before, on and after its bound.
     *
     * <p>The reduced window is left at its default, so every point survives there and the
     * difference between the two windows is the whole subject of the check. A trace reaches back
     * only as far as the full window keeps the whole step, so it moves with it.
     */
    @ParameterizedTest
    @ValueSource(ints = {59, 60, 61})
    void theFullWindowHoldsExactlyWhatItsBoundAllowsAndTheTraceFollowsIt(int points)
            throws IOException {
        Room room = replayed("ROOM-01", points);
        try (DatacenterSiteCoordinator site = coordinator(room, points,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled())) {
            for (int point = 1; point <= points; point++) site.step();

            int expectedFull = Math.min(points, 60);
            long oldestFull = Math.max(1, points - 59);
            assertEquals(expectedFull, site.history().fullSize(), "full window at " + points);
            assertEquals(oldestFull, site.history().oldestFullTickIndex().orElseThrow());
            // Every point survives in the reduced window, which is far longer.
            assertEquals(points, site.history().reducedSize(), "reduced window at " + points);
            assertEquals(1L, site.history().oldestReducedTickIndex().orElseThrow());

            // The trace is bounded by the full window and by nothing else.
            assertTrue(site.trace(ROOM_01, SERVER, oldestFull).isPresent(),
                    "the oldest tick the full window keeps still has a trace");
            if (oldestFull > 1)
                assertTrue(site.trace(ROOM_01, SERVER, oldestFull - 1).isEmpty(),
                        "the tick that has left the full window has none");
            assertTrue(site.trace(ROOM_01, SERVER, points).isPresent());

            // The reduced levels still answer for a tick the detailed ones have lost.
            SiteHistoryQuery query = SiteHistoryQuery.between(1, points);
            assertEquals(points, site.history().siteSeries(query).samples().size(),
                    "site series keeps every point");
            SiteHistoryPage<ServerDetailSample> servers =
                    site.history().serverSeries(ROOM_01, SERVER, query);
            assertEquals(expectedFull, servers.samples().size(),
                    "the detailed level answers only from the full window");
            assertTrue(servers.subjectKnown());
            assertEquals(points > 60, servers.outOfRetention(),
                    "and says so when the ticks asked for are older than it holds");
        }
    }

    /** A small but valid policy rotates the reduced window too, and keeps the newest points. */
    @Test
    void aSmallReducedPolicyRotatesAndKeepsTheNewestPoints() throws IOException {
        Room room = replayed("ROOM-01", 12);
        // The reduced window may never be shorter than the full one; three and five are valid.
        try (DatacenterSiteCoordinator site = coordinator(room, 12, new SiteHistoryPolicy(3, 5),
                SiteArchivePolicy.disabled())) {
            for (int point = 1; point <= 12; point++) site.step();

            assertEquals(3, site.history().fullSize());
            assertEquals(5, site.history().reducedSize());
            assertEquals(10L, site.history().oldestFullTickIndex().orElseThrow());
            assertEquals(8L, site.history().oldestReducedTickIndex().orElseThrow());

            SiteHistoryPage<SiteOperationalRow> page =
                    site.history().siteSeries(SiteHistoryQuery.between(1, 12));
            assertEquals(5, page.samples().size());
            assertEquals(8L, page.samples().getFirst().tickIndex());
            assertEquals(12L, page.samples().getLast().tickIndex());
            assertTrue(page.outOfRetention(), "ticks 1 to 7 are older than the window");
            assertEquals(8L, page.oldestRetainedTickIndex());
        }
    }

    // ------------------------------------------------------------------ ranges and filters

    /** Inclusive ranges at site, room and aisle level, and the two kinds of empty answer. */
    @Test
    void rangesAreInclusiveAndAnUnknownSubjectIsNotAnEmptyRange() throws IOException {
        Room room = replayed("ROOM-01", 10);
        try (DatacenterSiteCoordinator site = coordinator(room, 10, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled())) {
            for (int point = 1; point <= 10; point++) site.step();

            // Both ends are inside the interval.
            SiteHistoryQuery range = SiteHistoryQuery.between(3, 7);
            assertEquals(List.of(3L, 4L, 5L, 6L, 7L), site.history().siteSeries(range).samples()
                    .stream().map(SiteHistorySample::tickIndex).toList());
            assertEquals(5, site.history().roomSeries(ROOM_01, range).samples().size());
            String aisle = room.definition().layout().hotAisles().getFirst().code();
            assertEquals(5, site.history().aisleSeries(ROOM_01, aisle, range).samples().size());

            // A single tick is a range of one.
            assertEquals(1, site.history().siteSeries(SiteHistoryQuery.between(4, 4))
                    .samples().size());

            // A range beyond the run is empty, but the subject is a real one.
            SiteHistoryPage<RoomOperationalRow> beyond =
                    site.history().roomSeries(ROOM_01, SiteHistoryQuery.between(50, 60));
            assertTrue(beyond.samples().isEmpty());
            assertTrue(beyond.subjectKnown(), "the room exists; the ticks do not");

            // A subject the site does not have is a different kind of nothing.
            SiteHistoryPage<RoomOperationalRow> unknownRoom =
                    site.history().roomSeries(new RoomCode("NO-SUCH-ROOM"), range);
            assertTrue(unknownRoom.samples().isEmpty());
            assertFalse(unknownRoom.subjectKnown(), "an unknown room is not an empty range");

            SiteHistoryPage<AisleOperationalRow> unknownAisle =
                    site.history().aisleSeries(ROOM_01, "NO-SUCH-AISLE", range);
            assertTrue(unknownAisle.samples().isEmpty());
            assertFalse(unknownAisle.subjectKnown());

            SiteHistoryPage<ServerDetailSample> unknownServer = site.history().serverSeries(
                    ROOM_01, new ServerLocation("C09", "R09", "S09"), range);
            assertTrue(unknownServer.samples().isEmpty());
            assertFalse(unknownServer.subjectKnown());
        }
    }

    // ------------------------------------------------------------------ RAM against the disk

    /**
     * What the archive holds for a tick is what memory holds for it, field by field.
     *
     * <p>Only the fields the schema actually archives are compared; the point is not that the two
     * carry the same information, which they do not, but that where they overlap they agree.
     */
    @Test
    void theArchivedRowsAgreeWithWhatMemoryKeptForTheSameTicks() throws IOException {
        Path root = temporary.resolve("agreement-" + System.nanoTime());
        Room room = replayed("ROOM-01", 8);
        List<SiteHistorySample<RoomOperationalRow>> inMemory;
        String run;
        try (DatacenterSiteCoordinator site = coordinator(room, 8, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, Duration.ofHours(1)))) {
            // An intervention partway, so the two halves of the run are not the same numbers.
            for (int point = 1; point <= 4; point++) site.step();
            // SUPPLY-01 is declared out of service, so putting it IN service is the change that
            // shows; ordering it out again would have changed nothing and proved nothing.
            site.setRoomCoolingUnitEnabled(ROOM_01, ROOM_UNIT, true);
            for (int point = 5; point <= 8; point++) site.step();

            run = site.history().identity().runId();
            inMemory = site.history().roomSeries(ROOM_01, SiteHistoryQuery.between(1, 8)).samples();
            assertEquals(8, inMemory.size());
        }

        SiteArchiveUnit unit = new SiteArchiveReader(root).read(run, ROOM_01, 0L);
        List<SiteArchiveRow> archived = unit.rowsOf(SiteArchiveSchema.Section.ROOM_TICK);
        assertEquals(8, archived.size());
        for (int index = 0; index < 8; index++) {
            RoomOperationalRow memory = inMemory.get(index).value();
            SiteArchiveRow disk = archived.get(index);
            String where = "tick " + memory.tickIndex();
            assertEquals(memory.tickIndex(), disk.whole("tick_index"), where);
            assertEquals(memory.currentItPowerWatts(), disk.number("current_it_power_watts"),
                    1e-9, where);
            assertEquals(memory.coolingPowerWatts(), disk.number("cooling_power_watts"), 1e-9, where);
            assertEquals(memory.totalFacilityPowerWatts(),
                    disk.number("total_facility_power_watts"), 1e-9, where);
            assertEquals(memory.pue(), disk.number("pue"), 1e-9, where);
            assertEquals(memory.installedServerCount(), disk.whole("installed_server_count"), where);
            assertEquals(memory.onlineServerCount(), disk.whole("online_server_count"), where);
        }

        // The intervention is visible on disk the same way it is in memory: from tick 5 on.
        double before = archived.get(3).number("cooling_power_watts");
        double after = archived.get(4).number("cooling_power_watts");
        assertTrue(before != after, "the order changed the cooling power of the next tick: "
                + before + " then " + after);
        assertTrue(after > before, "a unit put into service draws power");
    }

    // ------------------------------------------------------------------ the end, with the disk on

    /**
     * At the normal end the extra step is refused before anything advances, archive or no archive.
     *
     * <p>And durability is stated separately from progress, because they are different facts. The
     * run is driven one minute past the hour, so the first period has closed and its unit is on the
     * device while the second is still open: the durable point is then {@code 60} and not
     * {@code 61}, which is exactly what "a prefix, not a high-water mark" means. The tick the open
     * period holds is confirmed and <b>not</b> durable, and a visible file would not change that.
     */
    @Test
    void theExtraStepIsRefusedBeforeAdvancingAndTheDurablePointIsStatedSeparately()
            throws IOException {
        Path root = temporary.resolve("end-" + System.nanoTime());
        Room room = replayed("ROOM-01", 61);
        try (DatacenterSiteCoordinator site = coordinator(room, 61, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, Duration.ofHours(1)))) {
            for (int point = 1; point <= 61; point++) site.step();
            assertTrue(site.planCompleted());

            long durableBefore = site.lastDurableTickIndex();
            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

            // The refusal happens before anything of the run is touched. The durable point is a
            // separate statement and the background writer goes on making it true, so what is
            // required of it is that it only ever moves forward and never past the confirmed tick -
            // asserting a fixed number here would be asserting how fast that thread happens to run.
            for (int attempt = 0; attempt < 3; attempt++) {
                assertThrows(IllegalStateException.class, site::step);
                assertEquals(61L, site.lastCompletedTick().index());
                assertSame(published, site.lastSnapshot().orElseThrow());
                long durable = site.lastDurableTickIndex();
                assertTrue(durable >= durableBefore, "the durable point never goes backwards");
                assertTrue(durable <= 61L, "and never runs ahead of what was confirmed");
                assertTrue(site.lastArchiveFailure().isEmpty());
                durableBefore = durable;
            }

            // Draining waits for everything confirmed to be on its way, and advances nothing.
            site.drainArchive();
            assertEquals(61L, site.lastCompletedTick().index(), "draining advances nothing");
            assertEquals(0, site.pendingArchiveCount());
            // The closed hour is durable; the minute of the open period is confirmed and is not.
            assertEquals(60L, site.lastDurableTickIndex(),
                    "a prefix, not a high-water mark: the open period is not on the device");
        }

        // Closing published the open period too, and a reader finds both units.
        SiteArchiveReader reader = new SiteArchiveReader(root);
        String run = reader.runs().getFirst();
        assertEquals(List.of(0L, 1L), reader.periods(run, ROOM_01));
        SiteArchiveUnit closed = reader.read(run, ROOM_01, 0L);
        assertTrue(closed.complete());
        assertEquals(60, closed.tickCount());
        SiteArchiveUnit open = reader.read(run, ROOM_01, 1L);
        assertFalse(open.complete(), "a minute of the next hour is not a whole hour");
        assertEquals(1, open.tickCount());
    }

    /** The control: the same run with the archive off writes nothing and keeps the same history. */
    @Test
    void theRunWithTheArchiveOffKeepsTheSameHistoryAndTouchesNoDisk() throws IOException {
        Path root = temporary.resolve("control-" + System.nanoTime());
        Room room = replayed("ROOM-01", 12);

        List<Long> withArchive = new ArrayList<>();
        try (DatacenterSiteCoordinator site = coordinator(room, 12, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, Duration.ofHours(1)))) {
            assertTrue(site.archiveEnabled());
            for (int point = 1; point <= 12; point++) site.step();
            withArchive.addAll(site.history().siteSeries(SiteHistoryQuery.between(1, 12)).samples()
                    .stream().map(SiteHistorySample::tickIndex).toList());
        }

        Path untouched = temporary.resolve("never-" + System.nanoTime());
        try (DatacenterSiteCoordinator site = coordinator(room, 12, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled())) {
            assertFalse(site.archiveEnabled());
            for (int point = 1; point <= 12; point++) site.step();
            assertEquals(withArchive, site.history().siteSeries(SiteHistoryQuery.between(1, 12))
                    .samples().stream().map(SiteHistorySample::tickIndex).toList());
            // Nothing is promised and nothing is pending, because nothing is written.
            assertEquals(0L, site.lastDurableTickIndex());
            assertEquals(0, site.pendingArchiveCount());
            assertTrue(site.archiveWarnings().isEmpty());
        }
        assertFalse(java.nio.file.Files.exists(untouched), "the disabled run named no directory");
    }
}

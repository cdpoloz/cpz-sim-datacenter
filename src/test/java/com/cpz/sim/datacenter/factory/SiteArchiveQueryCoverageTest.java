package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An answer that says what it covered, and a query that opens only what it needs.
 *
 * <h2>Why a list was not enough</h2>
 * <p>Over an archive, a short answer can mean five different things: a unit never written, a unit
 * written and broken, a period that legitimately held no tick, an interval the run had not reached
 * yet, and a subject with nothing to say. A bare list says the same in all five, and a consumer
 * averaging over it averages over a hole without knowing.
 *
 * @author CPZ
 */
@Timeout(120)
class SiteArchiveQueryCoverageTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RackLocation C01_R02 = new RackLocation("C01", new RackCode("R02"));

    // What an answer says about itself

    @Test
    void callsAWholeIntervalWhole(@TempDir Path directory) {
        Archive archive = run(directory, 120, MINUTE, HOUR);

        SiteArchiveQueryResult answer = archive.query(30L, 90L);

        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals("", answer.describeShortfall());
        assertEquals(List.of(new SiteArchiveTickRange(30L, 90L)), answer.covered());
        assertEquals(61L, answer.coveredTickCount());
        assertEquals(List.of(), answer.gaps());
        assertFalse(answer.missingBefore());
        assertFalse(answer.missingAfter());
        assertEquals(61 * 12, answer.rows().size());
        assertEquals(archive.runId, answer.runId());
        assertEquals(ROOM_01, answer.room());
    }

    @Test
    void saysWhenAnIntervalReachesBackBeforeTheArchiveOrPastIt(@TempDir Path directory)
            throws IOException {
        Archive archive = run(directory, 120, MINUTE, HOUR);
        // Drop the first hour, as a retention policy outside the archive might.
        Files.delete(SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 0L));

        SiteArchiveQueryResult before = archive.query(1L, 70L);
        assertFalse(before.complete());
        assertTrue(before.missingBefore());
        assertFalse(before.missingAfter());
        assertEquals(List.of(new SiteArchiveTickRange(61L, 70L)), before.covered());
        // An uncovered edge is missing coverage like any other. What the edge flags add is why it
        // is missing: the archive does not reach that far back, rather than a unit being gone
        // from the middle of it.
        assertEquals(List.of(new SiteArchiveTickRange(1L, 60L)), before.gaps());
        assertTrue(before.describeShortfall().contains("oldest tick"));

        SiteArchiveQueryResult after = archive.query(100L, 200L);
        assertFalse(after.complete());
        assertFalse(after.missingBefore());
        assertTrue(after.missingAfter(), "the run never reached tick 200");
        assertEquals(List.of(new SiteArchiveTickRange(100L, 120L)), after.covered());
        assertEquals(List.of(new SiteArchiveTickRange(121L, 200L)), after.gaps());
        assertTrue(after.describeShortfall().contains("newest tick"));
    }

    @Test
    void findsAHoleInTheMiddleAndSaysWhereItIs(@TempDir Path directory) throws IOException {
        Archive archive = run(directory, 240, MINUTE, HOUR);
        // The second hour is gone: ticks 61 to 120 are missing between two spans that are there.
        Files.delete(SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 1L));

        SiteArchiveQueryResult answer = archive.query(30L, 150L);

        assertFalse(answer.complete());
        assertEquals(List.of(new SiteArchiveTickRange(61L, 120L)), answer.gaps());
        assertEquals(List.of(new SiteArchiveTickRange(30L, 60L),
                new SiteArchiveTickRange(121L, 150L)), answer.covered());
        assertFalse(answer.missingBefore());
        assertFalse(answer.missingAfter());
        assertTrue(answer.describeShortfall().contains("the archive did not cover"));
        // The rows that are there are still there, and they are only the covered ones.
        assertEquals((31 + 30) * 12, answer.rows().size());
    }

    @Test
    void doesNotCallAPeriodWithNoTickAHole(@TempDir Path directory) {
        // Two hours per tick, one-hour periods: half the periods never held a tick and no file is
        // owed for them.
        Archive archive = run(directory, 6, Duration.ofHours(2), HOUR);

        SiteArchiveQueryResult answer = archive.query(1L, 6L);

        assertEquals(List.of(), answer.gaps(), "a period the step jumped over owes nothing");
        assertEquals(List.of(new SiteArchiveTickRange(1L, 6L)), answer.covered());
        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(List.of(1L, 3L, 5L, 7L, 9L, 11L),
                archive.reader.periods(archive.runId, ROOM_01));
    }

    @Test
    void reportsACorruptUnitAsADefectInsteadOfPretendingItWasEmpty(@TempDir Path directory)
            throws IOException {
        Archive archive = run(directory, 180, MINUTE, HOUR);
        Path broken = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 1L);
        byte[] whole = Files.readAllBytes(broken);
        Files.write(broken, java.util.Arrays.copyOf(whole, whole.length / 2));

        SiteArchiveQueryResult answer = archive.query(30L, 150L);

        assertFalse(answer.complete());
        assertEquals(1, answer.defects().size());
        assertEquals(broken, answer.defects().get(0).path());
        assertTrue(answer.describeShortfall().contains("could not be read"));
        // What survived is still returned, and it is marked as not being the whole story.
        assertFalse(answer.rows().isEmpty());
    }

    @Test
    void tellsAnEmptyAnswerFromAnIncompleteOne(@TempDir Path directory) {
        Archive archive = run(directory, 120, MINUTE, HOUR);

        // A rack the room does not have: nothing to say, and the interval was fully covered.
        SiteArchiveQueryResult nothing = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                new RackLocation("C99", new RackCode("R02")), 30L, 90L);

        assertTrue(nothing.isEmpty());
        assertTrue(nothing.complete(), nothing.describeShortfall());
        assertEquals(61L, nothing.coveredTickCount());
    }

    @Test
    void answersNothingAtAllForARunOrRoomItDoesNotHave(@TempDir Path directory) {
        Archive archive = run(directory, 60, MINUTE, HOUR);

        SiteArchiveQueryResult ghostRun = archive.reader.serverRowsInRack("run-ghost", ROOM_01,
                C01_R02, 1L, 10L);
        SiteArchiveQueryResult ghostRoom = archive.reader.serverRowsInRack(archive.runId,
                new RoomCode("ROOM-GHOST"), C01_R02, 1L, 10L);

        for (SiteArchiveQueryResult answer : List.of(ghostRun, ghostRoom)) {
            assertTrue(answer.isEmpty());
            assertFalse(answer.complete(), "nothing is known about it, which is not completeness");
            assertTrue(answer.missingBefore() && answer.missingAfter());
        }
        assertThrows(IllegalArgumentException.class,
                () -> archive.reader.roomRows(archive.runId, ROOM_01, 10L, 1L));
        assertThrows(IllegalArgumentException.class,
                () -> archive.reader.roomRows(archive.runId, ROOM_01, 0L, 1L));
    }

    // What a query opens

    @Test
    void opensOnlyTheUnitsThatCanHoldTheTicks(@TempDir Path directory) {
        Counting counting = new Counting();
        Archive archive = run(directory, 600, MINUTE, HOUR);
        SiteArchiveReader counted = new SiteArchiveReader(archive.root, counting);

        counting.opened.set(0);
        SiteArchiveQueryResult answer = counted.serverRowsInRack(archive.runId, ROOM_01,
                C01_R02, 70L, 75L);

        assertEquals(6 * 12, answer.rows().size());
        assertTrue(answer.complete(), answer.describeShortfall());
        // Ten hours are on disk. The answer needs one of them, plus the configuration and the two
        // header reads that establish the edges: nothing like walking the archive.
        assertEquals(10, counted.periods(archive.runId, ROOM_01).size());
        assertTrue(counting.opened.get() <= 4,
                "a one-hour question opened " + counting.opened.get() + " files");
    }

    @Test
    void isNotDisturbedByACorruptUnitOutsideTheInterval(@TempDir Path directory)
            throws IOException {
        Counting counting = new Counting();
        Archive archive = run(directory, 600, MINUTE, HOUR);
        // Hour 8 is wrecked and the question is about hour 1.
        Path broken = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 8L);
        Files.write(broken, "not a unit at all".getBytes(StandardCharsets.UTF_8));
        SiteArchiveReader counted = new SiteArchiveReader(archive.root, counting);

        counting.opened.set(0);
        SiteArchiveQueryResult answer = counted.serverRowsInRack(archive.runId, ROOM_01,
                C01_R02, 70L, 75L);

        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(List.of(), answer.defects(), "a file nobody opened cannot be a defect");
        assertEquals(6 * 12, answer.rows().size());
        assertTrue(counting.opened.get() <= 4);
        // Ask about hour 8 and it is found at once.
        assertFalse(counted.serverRowsInRack(archive.runId, ROOM_01, C01_R02, 481L, 490L)
                .defects().isEmpty());
    }

    // What the writer remembers

    @Test
    void forgetsEachPeriodAsSoonAsEveryRoomHasPublishedIt(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-bounded");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds,
                new SiteHistoryPolicy(0, 1));
        // A period per tick, so two hundred rotations in two hundred ticks.
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(directory.resolve("archive"), MINUTE))) {
            for (int tick = 0; tick < 200; tick++) {
                coordinator.step();
                writer.offer(coordinator.lastSnapshot().orElseThrow());
                // One period is being rotated out at a time and nothing accumulates behind it.
                assertTrue(writer.unfinishedPeriodCount() <= 1,
                        "tick " + (tick + 1) + " left " + writer.unfinishedPeriodCount()
                                + " periods remembered");
            }
            assertTrue(writer.unfinishedPeriodCount() <= 1);
        }
        coordinator.close();
    }

    @Test
    void keepsTrackOfAPeriodOneRoomStillOwes(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-partial");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds,
                new SiteHistoryPolicy(0, 1));
        // The second room cannot be written: its directory is a file.
        Files.createDirectories(SiteArchiveLayout.runDirectory(root, "run-partial"));
        Path blocked = SiteArchiveLayout.runDirectory(root, "run-partial")
                .resolve(SiteArchiveLayout.encode(ROOM_02.value(), "roomCode"));
        Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));
        SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(root, MINUTE));

        coordinator.step();
        writer.offer(coordinator.lastSnapshot().orElseThrow());
        coordinator.step();
        assertThrows(SiteArchiveException.class,
                () -> writer.offer(coordinator.lastSnapshot().orElseThrow()));

        // Period 0 was published by the first room and not by the second, so it is remembered.
        assertEquals(1, writer.unfinishedPeriodCount());

        Files.delete(blocked);
        writer.offer(coordinator.lastSnapshot().orElseThrow());

        // Now it is whole and forgotten again. A period still being filled is not remembered at
        // all: the map holds only periods some room has published and some room has not.
        assertEquals(0, writer.unfinishedPeriodCount());
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(0L), reader.periods("run-partial", ROOM_01));
        assertEquals(List.of(0L), reader.periods("run-partial", ROOM_02));
        writer.closeAndFlush();
        coordinator.close();
    }

    // Helpers

    /** Counts every file the reader opens. */
    private static final class Counting implements SiteArchiveFileSystem {

        private final AtomicInteger opened = new AtomicInteger();

        @Override
        public InputStream newInputStream(Path file) throws IOException {
            opened.incrementAndGet();
            return SiteArchiveFileSystem.REAL.newInputStream(file);
        }
    }

    private record Archive(Path root, String runId, SiteArchiveReader reader) {

        private SiteArchiveQueryResult query(long first, long last) {
            return reader.serverRowsInRack(runId, ROOM_01, C01_R02, first, last);
        }
    }

    private static Archive run(Path directory, int ticks, Duration step, Duration period) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 1),
                SiteArchivePolicy.under(root, period))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < ticks; tick++) coordinator.step();
        }
        return new Archive(root, runId, new SiteArchiveReader(root));
    }
}

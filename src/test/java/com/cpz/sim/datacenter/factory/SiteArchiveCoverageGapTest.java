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
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Coverage of the <b>whole</b> interval that was asked for, not only of the stretch between two
 * things that were found.
 *
 * <h2>The defect this class was written for</h2>
 * <p>Gaps used to be computed as the holes <b>between</b> recovered spans. A hole needs two spans
 * around it to be seen that way, so an interval that fell entirely into a missing period, or that
 * ran off the edge of one that was found, produced no gap at all - and {@code complete()} answered
 * {@code true} over an answer that was missing most of its ticks. With units for ticks 1-60 and
 * 121-180 and the one for 61-120 gone, a question about 61-120 came back empty and called itself
 * complete.
 *
 * <p>What a query covers is now the <b>complement</b> of its clipped, merged coverage inside the
 * interval it was asked about, so a hole at either end counts exactly as much as one in the middle.
 *
 * @author CPZ
 */
@Timeout(300)
class SiteArchiveCoverageGapTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RackLocation C01_R02 = new RackLocation("C01", new RackCode("R02"));

    // The four questions of the annex, over a run whose middle hour is gone

    @Test
    void seesTheMissingHourWhicheverWayItIsAskedAbout(@TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory);
        fixture.removeMiddleHour();

        assertAnswer(fixture.query(61L, 120L), 0L, List.of(range(61L, 120L)));
        assertAnswer(fixture.query(61L, 125L), 5L, List.of(range(61L, 120L)));
        assertAnswer(fixture.query(55L, 65L), 6L, List.of(range(61L, 65L)));
        assertAnswer(fixture.query(55L, 125L), 11L, List.of(range(61L, 120L)));
    }

    @Test
    void callsTheWholeIntervalWholeOnceTheHourIsBackAndCountsTheRackRowsAgain(
            @TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory);
        fixture.removeMiddleHour();
        assertFalse(fixture.query(55L, 65L).complete());

        fixture.restoreMiddleHour();

        SiteArchiveQueryResult answer = fixture.query(55L, 65L);
        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals("", answer.describeShortfall());
        assertEquals(List.of(), answer.gaps());
        assertEquals(11L, answer.coveredTickCount());
        assertEquals(List.of(range(55L, 65L)), answer.covered());
        // The regression of MS06a.1.1, with both units present: eleven ticks of twelve slots,
        // seventy-two of them out of the first hour and sixty out of the second.
        assertEquals(132, answer.rows().size());
        long inFirstHour = answer.rows().stream().filter(row -> row.whole("tick_index") <= 60L)
                .count();
        assertEquals(72L, inFirstHour);
        assertEquals(60L, answer.rows().size() - inFirstHour);
    }

    // Edges, several holes and the exact boundaries

    @Test
    void countsAHoleAtEitherEndExactlyLikeOneInTheMiddle(@TempDir Path directory)
            throws IOException {
        Fixture fixture = Fixture.of(directory);
        fixture.remove(0L);

        // The interval starts inside the hour that is gone: a leading hole.
        assertAnswer(fixture.query(30L, 150L), 90L, List.of(range(30L, 60L)));
        // And one that ends inside it, with nothing recovered at all.
        assertAnswer(fixture.query(1L, 60L), 0L, List.of(range(1L, 60L)));

        fixture.restore(0L);
        fixture.remove(2L);
        // Now the hole is at the end.
        assertAnswer(fixture.query(100L, 180L), 21L, List.of(range(121L, 180L)));
        // And with everything back, an interval that runs past what the site ever produced.
        fixture.restore(2L);
        assertAnswer(fixture.query(170L, 200L), 11L, List.of(range(181L, 200L)));
        assertTrue(fixture.query(170L, 200L).missingAfter());
    }

    @Test
    void reportsEveryHoleWhenMoreThanOneIsMissing(@TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory, 300);
        fixture.remove(1L);
        fixture.remove(3L);

        SiteArchiveQueryResult answer = fixture.query(1L, 300L);

        assertFalse(answer.complete());
        assertEquals(List.of(range(61L, 120L), range(181L, 240L)), answer.gaps());
        assertEquals(List.of(range(1L, 60L), range(121L, 180L), range(241L, 300L)),
                answer.covered());
        assertEquals(180L, answer.coveredTickCount());
        assertTrue(answer.describeShortfall().contains("61"));
    }

    @Test
    void answersTheExactBoundariesOfTheHourThatIsThere(@TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory);
        fixture.removeMiddleHour();

        // The last tick of the hour that is present and the first of the one that is not.
        assertAnswer(fixture.query(60L, 60L), 1L, List.of());
        assertAnswer(fixture.query(61L, 61L), 0L, List.of(range(61L, 61L)));
        assertAnswer(fixture.query(120L, 120L), 0L, List.of(range(120L, 120L)));
        assertAnswer(fixture.query(121L, 121L), 1L, List.of());
        assertTrue(fixture.query(60L, 60L).complete());
        assertTrue(fixture.query(121L, 121L).complete());
    }

    @Test
    void callsAnEmptyArchiveEmptyRatherThanComplete(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        SiteArchiveReader reader = new SiteArchiveReader(root);

        SiteArchiveQueryResult answer =
                reader.serverRowsInRack("run-nothing", ROOM_01, C01_R02, 1L, 10L);

        assertFalse(answer.complete());
        assertTrue(answer.isEmpty());
        assertEquals(List.of(range(1L, 10L)), answer.gaps());
        assertEquals(0L, answer.coveredTickCount());
        assertTrue(answer.missingBefore() && answer.missingAfter());
        assertEquals(site.roomCount(), 2);
    }

    // The three kinds of nothing stay apart

    @Test
    void tellsMissingCoverageFromCorruptionAndFromAFilterThatMatchedNothing(
            @TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory);

        // A filter that matches nothing over data that is all there.
        SiteArchiveQueryResult noMatch = fixture.reader.serverRowsInRack(fixture.runId, ROOM_01,
                new RackLocation("C99", new RackCode("R02")), 55L, 65L);
        assertTrue(noMatch.isEmpty());
        assertTrue(noMatch.complete(), noMatch.describeShortfall());
        assertEquals(List.of(), noMatch.gaps());
        assertEquals(List.of(), noMatch.defects());

        // Coverage missing: the unit is not there.
        fixture.removeMiddleHour();
        SiteArchiveQueryResult missing = fixture.query(61L, 120L);
        assertFalse(missing.complete());
        assertEquals(List.of(range(61L, 120L)), missing.gaps());
        assertEquals(List.of(), missing.defects());

        // Corruption: the unit is there and unreadable, which is a defect and not a gap.
        fixture.restoreMiddleHour();
        fixture.corrupt(1L);
        SiteArchiveQueryResult broken = fixture.query(61L, 120L);
        assertFalse(broken.complete());
        assertEquals(1, broken.defects().size());
        assertEquals(List.of(range(61L, 120L)), broken.gaps(),
                "a unit that cannot be read covers nothing");
        assertTrue(broken.describeShortfall().contains("could not be read"));
    }

    @Test
    void doesNotCallAPeriodTheStepJumpedOverAHole(@TempDir Path directory) {
        // Two hours per tick against one-hour periods: half the periods never held a tick.
        Fixture fixture = Fixture.of(directory, 6, Duration.ofHours(2), HOUR);

        SiteArchiveQueryResult answer = fixture.query(1L, 6L);

        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(List.of(), answer.gaps());
        assertEquals(6L, answer.coveredTickCount());
        assertEquals(List.of(1L, 3L, 5L, 7L, 9L, 11L),
                fixture.reader.periods(fixture.runId, ROOM_01));
    }

    @Test
    void stillOpensOnlyTheUnitsThatCanHoldTheTicks(@TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory, 600);
        fixture.remove(5L);
        Counting counting = new Counting();
        SiteArchiveReader counted = new SiteArchiveReader(fixture.root, counting);

        counting.opened.set(0);
        SiteArchiveQueryResult answer = counted.serverRowsInRack(fixture.runId, ROOM_01,
                C01_R02, 70L, 75L);

        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(6 * 12, answer.rows().size());
        assertEquals(9, counted.periods(fixture.runId, ROOM_01).size());
        assertTrue(counting.opened.get() <= 4,
                "a one-hour question opened " + counting.opened.get() + " files");
        // And the room is still the key. The server code repeats across rooms - that is the
        // whole point of keying by the pair - so what has to differ is what each room measured.
        SiteArchiveRow here = counted.serverRowsInRack(fixture.runId, ROOM_01, C01_R02, 70L, 70L)
                .rows().get(0);
        SiteArchiveRow there = counted.serverRowsInRack(fixture.runId, ROOM_02, C01_R02, 70L, 70L)
                .rows().get(0);
        assertEquals(here.text("server_code"), there.text("server_code"));
        assertNotEquals(here, there);
    }

    @Test
    void protectsTheEndsOfTheIntervalFromOverflowing(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory);

        SiteArchiveQueryResult answer = fixture.reader.serverRowsInRack(fixture.runId, ROOM_01,
                C01_R02, Long.MAX_VALUE - 1L, Long.MAX_VALUE);

        assertFalse(answer.complete());
        assertTrue(answer.isEmpty());
        assertEquals(List.of(range(Long.MAX_VALUE - 1L, Long.MAX_VALUE)), answer.gaps());
        assertTrue(answer.missingAfter());
        // The whole of time, asked for at once: the run produced ticks 1 to 180 and everything
        // after that is one hole, computed without overflowing either end.
        SiteArchiveQueryResult everything = fixture.reader.serverRowsInRack(fixture.runId, ROOM_01,
                C01_R02, 1L, Long.MAX_VALUE);
        assertFalse(everything.complete());
        assertEquals(List.of(range(1L, 180L)), everything.covered());
        assertEquals(List.of(range(181L, Long.MAX_VALUE)), everything.gaps());
        assertEquals(180L, everything.coveredTickCount());
    }

    // Helpers

    private static SiteArchiveTickRange range(long first, long last) {
        return new SiteArchiveTickRange(first, last);
    }

    private static void assertAnswer(SiteArchiveQueryResult answer, long coveredTicks,
            List<SiteArchiveTickRange> gaps) {
        String where = "[" + answer.requested().firstTickIndex() + ", "
                + answer.requested().lastTickIndex() + "]";
        assertEquals(coveredTicks, answer.coveredTickCount(), where + " covered ticks");
        assertEquals(gaps, answer.gaps(), where + " missing ticks");
        assertEquals(gaps.isEmpty(), answer.complete(), where + " completeness");
        assertEquals(coveredTicks * 12L, answer.rows().size(), where + " rows");
    }

    /** Counts every file the reader opens. */
    private static final class Counting implements SiteArchiveFileSystem {

        private final AtomicInteger opened = new AtomicInteger();

        @Override
        public InputStream newInputStream(Path file) throws IOException {
            opened.incrementAndGet();
            return SiteArchiveFileSystem.REAL.newInputStream(file);
        }
    }

    /** A real archive whose units can be taken away and put back. */
    private record Fixture(Path root, Path aside, String runId, SiteArchiveReader reader) {

        private static Fixture of(Path directory) {
            return of(directory, 180);
        }

        private static Fixture of(Path directory, int ticks) {
            return of(directory, ticks, MINUTE, HOUR);
        }

        private static Fixture of(Path directory, int ticks, Duration step, Duration period) {
            DatacenterSiteDefinition site =
                    SiteArchiveScenario.write(directory.resolve("scenario"));
            Path root = directory.resolve("archive");
            String runId;
            try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step,
                    RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 1),
                    SiteArchivePolicy.under(root, period))) {
                runId = coordinator.history().identity().runId();
                for (int tick = 0; tick < ticks; tick++) coordinator.step();
            }
            return new Fixture(root, directory.resolve("aside"), runId,
                    new SiteArchiveReader(root));
        }

        private SiteArchiveQueryResult query(long first, long last) {
            return reader.serverRowsInRack(runId, ROOM_01, C01_R02, first, last);
        }

        private void removeMiddleHour() throws IOException {
            remove(1L);
        }

        private void restoreMiddleHour() throws IOException {
            restore(1L);
        }

        private void remove(long period) throws IOException {
            Files.createDirectories(aside);
            Files.move(SiteArchiveLayout.unitFile(root, runId, ROOM_01, period),
                    aside.resolve(SiteArchiveLayout.unitName(period)),
                    StandardCopyOption.REPLACE_EXISTING);
        }

        private void restore(long period) throws IOException {
            Files.move(aside.resolve(SiteArchiveLayout.unitName(period)),
                    SiteArchiveLayout.unitFile(root, runId, ROOM_01, period),
                    StandardCopyOption.REPLACE_EXISTING);
        }

        private void corrupt(long period) throws IOException {
            Files.write(SiteArchiveLayout.unitFile(root, runId, ROOM_01, period),
                    "not a unit at all".getBytes(StandardCharsets.UTF_8));
        }
    }
}

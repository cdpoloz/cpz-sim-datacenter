package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a published period is complete, and when it only looks it.
 *
 * <h2>What "complete" used to mean, and what it means now</h2>
 * <p>A period used to be published as complete whenever the next tick rotated it out, and as
 * incomplete whenever a close ended it. Both are guesses about the clock made from the shape of
 * the call. A run that stops exactly on the hour closed a <b>whole</b> hour and said it was cut
 * short; a step of seven minutes rotated out a block that stopped four minutes early and said it
 * was whole.
 *
 * <p>Completeness is now a question about instants: a period is complete when a tick lands exactly
 * on its end. At one minute per tick an hour ends on tick 60, at ninety seconds on tick 40, and at
 * seven minutes on no tick at all. Nothing here counts ticks per hour.
 *
 * @author CPZ
 */
@Timeout(120)
class SiteArchivePeriodBoundaryTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");

    @Test
    void closingAMinuteShortOfTheHourPublishesAnIncompleteHour(@TempDir Path directory) {
        Archive archive = run(directory, 59);

        SiteArchiveUnit unit = archive.read(0L);

        assertEquals(59, unit.tickCount());
        assertEquals(1L, unit.firstTickIndex());
        assertEquals(59L, unit.lastTickIndex());
        assertFalse(unit.complete(), "tick 59 is not the end of the hour");
        assertEquals(List.of(0L), archive.periods());
    }

    @Test
    void closingExactlyOnTheHourPublishesACompleteHour(@TempDir Path directory) {
        Archive archive = run(directory, 60);

        SiteArchiveUnit unit = archive.read(0L);

        assertEquals(60, unit.tickCount());
        assertEquals(60L, unit.lastTickIndex());
        assertTrue(unit.complete(), "tick 60 is the last instant of the hour");
        assertEquals(Duration.ZERO, unit.periodStart());
        assertEquals(HOUR, unit.periodEnd());
        assertEquals(List.of(0L), archive.periods());
    }

    @Test
    void closingOneTickPastTheHourPublishesOneCompleteAndOneOpenPeriod(@TempDir Path directory) {
        Archive archive = run(directory, 61);

        assertEquals(List.of(0L, 1L), archive.periods());
        SiteArchiveUnit whole = archive.read(0L);
        assertEquals(60, whole.tickCount());
        assertTrue(whole.complete());
        SiteArchiveUnit started = archive.read(1L);
        assertEquals(1, started.tickCount());
        assertEquals(61L, started.firstTickIndex());
        assertFalse(started.complete(), "an hour that holds one minute is not an hour");
        assertEquals(HOUR, started.periodStart());
        assertEquals(Duration.ofHours(2), started.periodEnd());
    }

    @Test
    void closingOnTheSecondHourPublishesTwoCompleteHours(@TempDir Path directory) {
        Archive archive = run(directory, 120);

        assertEquals(List.of(0L, 1L), archive.periods());
        assertTrue(archive.read(0L).complete());
        assertTrue(archive.read(1L).complete());
        assertEquals(60, archive.read(1L).tickCount());
        assertEquals(61L, archive.read(1L).firstTickIndex());
        assertEquals(120L, archive.read(1L).lastTickIndex());
    }

    @Test
    void restartingOnTheHourLeavesACompleteHourBehindAndAnEmptyRunAhead(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String first;
        String second;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, HOUR))) {
            first = coordinator.history().identity().runId();
            for (int tick = 0; tick < 60; tick++) coordinator.step();

            // The restart drains the run that ends, which closes its open period exactly on the
            // hour.
            coordinator.restart();
            second = coordinator.history().identity().runId();
            for (int tick = 0; tick < 59; tick++) coordinator.step();
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);

        assertTrue(reader.read(first, ROOM_01, 0L).complete(), "the run that ended did so on the hour");
        assertEquals(60, reader.read(first, ROOM_01, 0L).tickCount());
        assertFalse(reader.read(second, ROOM_01, 0L).complete(), "the new run stopped a minute short");
        assertEquals(59, reader.read(second, ROOM_01, 0L).tickCount());
        // Both runs start their ticks at 1 and neither borrows the other's periods.
        assertEquals(1L, reader.read(second, ROOM_01, 0L).firstTickIndex());
        assertEquals(List.of(0L), reader.periods(first, ROOM_01));
        assertEquals(List.of(0L), reader.periods(second, ROOM_01));
    }

    @Test
    void neverAssumesSixtyTicksMakeAnHour(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");

        // Ninety seconds: forty ticks make exactly one hour, so tick 40 completes period 0.
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site,
                Duration.ofSeconds(90), RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root.resolve("ninety"), HOUR))) {
            for (int tick = 0; tick < 40; tick++) coordinator.step();
        }
        SiteArchiveReader ninety = new SiteArchiveReader(root.resolve("ninety"));
        SiteArchiveUnit onTheHour = ninety.read(ninety.runs().get(0), ROOM_01, 0L);
        assertEquals(40, onTheHour.tickCount());
        assertTrue(onTheHour.complete());

        // Seven minutes: no tick lands on the hour at all, so no period of this run is ever
        // complete, not even the ones the next tick rotates out.
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site,
                Duration.ofMinutes(7), RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root.resolve("seven"), HOUR))) {
            for (int tick = 0; tick < 18; tick++) coordinator.step();
        }
        SiteArchiveReader seven = new SiteArchiveReader(root.resolve("seven"));
        String run = seven.runs().get(0);
        assertEquals(List.of(0L, 1L, 2L), seven.periods(run, ROOM_01));
        for (long period : seven.periods(run, ROOM_01))
            assertFalse(seven.read(run, ROOM_01, period).complete(),
                    "period " + period + " ends at " + (period + 1) + " h and no tick lands there");
        // Period 0 holds ticks 1 to 8, which end at 56 minutes: four minutes short of the hour.
        assertEquals(8, seven.read(run, ROOM_01, 0L).tickCount());
        assertEquals(8L, seven.read(run, ROOM_01, 0L).lastTickIndex());
    }

    @Test
    void completesAPeriodOfAnyConfiguredLength(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");

        // A five-minute period at one minute per tick: ticks 1 to 5, 6 to 10, and a short tail.
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, Duration.ofMinutes(5)))) {
            for (int tick = 0; tick < 12; tick++) coordinator.step();
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);
        String run = reader.runs().get(0);

        assertEquals(List.of(0L, 1L, 2L), reader.periods(run, ROOM_01));
        assertTrue(reader.read(run, ROOM_01, 0L).complete());
        assertTrue(reader.read(run, ROOM_01, 1L).complete());
        assertFalse(reader.read(run, ROOM_01, 2L).complete());
        assertEquals(2, reader.read(run, ROOM_01, 2L).tickCount());
        assertEquals(Duration.ofMinutes(5), reader.read(run, ROOM_01, 0L).periodLength());
    }

    // Helpers

    private record Archive(SiteArchiveReader reader, String runId) {

        private SiteArchiveUnit read(long period) {
            return reader.read(runId, ROOM_01, period);
        }

        private List<Long> periods() {
            return reader.periods(runId, ROOM_01);
        }
    }

    private static Archive run(Path directory, int ticks) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, HOUR))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < ticks; tick++) coordinator.step();
        }
        return new Archive(new SiteArchiveReader(root), runId);
    }
}

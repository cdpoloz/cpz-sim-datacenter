package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The properties MS06h added, held together over runs long enough to break them.
 *
 * <p>The per-stage classes prove each fix where it lives. This one asks the questions that only a
 * whole run can answer: does anything grow without bound once the archive is on, does the
 * simulation still come out identical with and without a disk underneath it, and does a site that
 * is closed and restarted over and over leave every run readable and separate.
 *
 * @author CPZ
 */
@Timeout(300)
class SiteHistoryAnnexRegressionTest {

    private static final Path MULTIROOM = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void producesTheSameSimulationWithTheDiskUnderneathItAndWithout(@TempDir Path directory) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        List<String> withoutDisk = new ArrayList<>();
        List<String> withDisk = new ArrayList<>();
        List<Long> withoutTicks = new ArrayList<>();
        List<Long> withTicks = new ArrayList<>();

        try (DatacenterSiteCoordinator plain = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.none())) {
            for (int tick = 0; tick < 10; tick++) {
                plain.step();
                withoutTicks.add(plain.lastCompletedTick().index());
                withoutDisk.add(dump(plain.lastSnapshot().orElseThrow()));
            }
        }
        try (DatacenterSiteCoordinator archived = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(60, 525_600),
                SiteArchivePolicy.under(directory.resolve("archive"), Duration.ofMinutes(3)))) {
            for (int tick = 0; tick < 10; tick++) {
                archived.step();
                withTicks.add(archived.lastCompletedTick().index());
                withDisk.add(dump(archived.lastSnapshot().orElseThrow()));
            }
            archived.drainArchive();
            assertEquals(List.of(), archived.archiveWarnings());
            assertEquals(9L, archived.lastDurableTickIndex());
        }

        assertEquals(withoutTicks, withTicks, "the clock must not notice the disk");
        assertEquals(withoutDisk, withDisk, "nor must a single number of the publications");
    }

    @Test
    void growsNothingWithoutBoundOverALongRunWithTheArchiveOn(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        int ticks = 300;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(8, 24),
                // One period per tick: three hundred rotations, three hundred publications.
                SiteArchivePolicy.under(root, MINUTE))) {
            for (int tick = 0; tick < ticks; tick++) {
                coordinator.step();
                assertTrue(coordinator.history().fullSize() <= 8);
                assertTrue(coordinator.history().reducedSize() <= 24);
                assertTrue(coordinator.pendingArchiveCount()
                        <= SiteDurableArchive.DEFAULT_QUEUE_CAPACITY);
                assertTrue(coordinator.archiveWarnings().size()
                        <= SiteDurableArchive.WARNING_WINDOW);
            }
            coordinator.drainArchive();

            assertEquals(8, coordinator.history().fullSize());
            assertEquals(24, coordinator.history().reducedSize());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(List.of(), coordinator.archiveWarnings());
            assertEquals(0L, coordinator.droppedArchiveWarningCount());
            assertEquals(299L, coordinator.lastDurableTickIndex());
        }
        // Every one of the three hundred periods is on disk for both rooms, and the last one went
        // down when the site closed.
        SiteArchiveReader reader = new SiteArchiveReader(root);
        String runId = reader.runs().get(0);
        assertEquals(ticks, reader.periods(runId, ROOM_01).size());
        assertEquals(ticks, reader.periods(runId, ROOM_02).size());
        assertTrue(reader.hasRunConfiguration(runId));
    }

    @Test
    void keepsEveryRunSeparateAndReadableAcrossRepeatedRestarts(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        List<String> runs = new ArrayList<>();
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 4),
                SiteArchivePolicy.under(root, Duration.ofMinutes(2)))) {
            for (int run = 0; run < 5; run++) {
                runs.add(coordinator.history().identity().runId());
                for (int tick = 0; tick < 4; tick++) coordinator.step();
                if (run < 4) coordinator.restart();
            }
            coordinator.drainArchive();
        }

        assertEquals(5, runs.stream().distinct().count());
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(runs.stream().sorted().toList(), reader.runs());
        for (String run : runs) {
            assertEquals(run, reader.readRunConfiguration(run).runId());
            assertEquals(List.of(0L, 1L), reader.periods(run, ROOM_01));
            // Each run starts its ticks at 1 again and none of them borrows another's rows.
            SiteArchiveQueryResult answer = reader.roomRows(run, ROOM_01, 1L, 4L);
            assertTrue(answer.complete(), answer.describeShortfall());
            assertEquals(4, answer.rows().size());
            assertEquals(run, reader.read(run, ROOM_01, 0L).runId());
            assertEquals(List.of(0L, 1L),
                    reader.inspect(run, List.of(ROOM_01, ROOM_02), 0L, 1L).completeSitePeriods());
        }
        // Different runs of the same scenario and seed hold the same numbers under different names.
        assertNotEquals(runs.get(0), runs.get(1));
        assertEquals(reader.read(runs.get(0), ROOM_01, 0L).rowsOf(
                        SiteArchiveSchema.Section.ROOM_TICK).size(),
                reader.read(runs.get(1), ROOM_01, 0L).rowsOf(
                        SiteArchiveSchema.Section.ROOM_TICK).size());
    }

    @Test
    void leavesNoThreadAndNoTemporaryFileBehindWhenEveryRunIsClosed(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        int before = archiveThreads();

        for (int round = 0; round < 3; round++) {
            try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                    RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 4),
                    SiteArchivePolicy.under(root, Duration.ofMinutes(2)))) {
                for (int tick = 0; tick < 5; tick++) coordinator.step();
            }
        }

        assertEquals(before, archiveThreads(), "every writer thread is joined by its close");
        List<Path> leftovers = new ArrayList<>();
        try (var files = Files.walk(root)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> SiteArchiveLayout.isTemporary(path.getFileName().toString()))
                    .forEach(leftovers::add);
        }
        assertEquals(List.of(), leftovers, "a clean close leaves no half-written unit");
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(3, reader.runs().size());
        for (String run : reader.runs())
            assertTrue(reader.inspect(run, List.of(ROOM_01, ROOM_02), 0L, 2L).isClean(),
                    "run " + run + " is not clean");
    }

    @Test
    void stillKeepsTheReducedSeriesOverTicksTheDiskAlreadyHolds(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 8),
                SiteArchivePolicy.under(root, Duration.ofMinutes(4)))) {
            String runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 12; tick++) coordinator.step();
            coordinator.drainArchive();

            // Memory holds the recent ticks at two levels of detail, and the disk holds the ones
            // memory has let go. Neither pretends to be the other.
            assertEquals(2, coordinator.history().fullSize());
            assertEquals(8, coordinator.history().reducedSize());
            assertEquals(5L, coordinator.history().oldestReducedTickIndex().orElseThrow());
            SiteArchiveReader reader = new SiteArchiveReader(root);
            SiteArchiveQueryResult early = reader.roomRows(runId, ROOM_01, 1L, 4L);
            assertTrue(early.complete(), early.describeShortfall());
            assertEquals(4, early.rows().size());
            assertTrue(coordinator.history().findPoint(1L).isEmpty());
        }
    }

    @Test
    void endsTheRunPromisingExactlyWhatCanBeReadBack(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String runId;
        long durable;
        // Four ticks to a period and thirty ticks: seven whole periods and two ticks over.
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(4, 16),
                SiteArchivePolicy.under(root, Duration.ofMinutes(4)))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 30; tick++) coordinator.step();
            coordinator.drainArchive();

            // The promise is the end of the last period that is whole on disk for both rooms, not
            // the last tick confirmed and not the last tick written.
            durable = coordinator.lastDurableTickIndex();
            assertEquals(28L, durable);
            assertEquals(30L, coordinator.lastCompletedTick().index());
        }

        // Everything promised can be read back, with no gap anywhere in it.
        SiteArchiveReader reader = new SiteArchiveReader(root);
        for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
            SiteArchiveQueryResult promised = reader.roomRows(runId, room, 1L, durable);
            assertTrue(promised.complete(), promised.describeShortfall());
            assertEquals(List.of(), promised.gaps());
            assertEquals((int) durable, promised.rows().size());
        }
        // And a question that runs past what the run ever reached says exactly which ticks are
        // not there, rather than answering short and calling itself complete.
        SiteArchiveQueryResult beyond = reader.roomRows(runId, ROOM_01, 25L, 40L);
        assertFalse(beyond.complete());
        assertEquals(List.of(new SiteArchiveTickRange(31L, 40L)), beyond.gaps());
        assertEquals(6, beyond.rows().size());
    }

    // Helpers

    private static int archiveThreads() {
        int found = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet())
            if ("cpz-site-archive".equals(thread.getName()) && thread.isAlive()) found++;
        return found;
    }

    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder text = new StringBuilder(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                text.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        text.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        return text.toString();
    }

}

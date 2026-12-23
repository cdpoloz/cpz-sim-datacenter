package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recovery seen from the site: what a retry has to finish, and what a failure must leave alone.
 *
 * <p>A disk failure is forced by putting a <b>file</b> where the run's directory belongs. Every
 * attempt then fails at the same point, every time, with no timing and no permissions involved,
 * and deleting the file makes the very same retry succeed.
 *
 * @author CPZ
 */
@Timeout(120)
class DatacenterSiteCoordinatorArchiveRecoveryTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void finishesTheDurableCopyWhenARetryFollowsAFailedClose(@TempDir Path directory)
            throws IOException {
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE);
        String runId = coordinator.history().identity().runId();
        Path blocked = blockRunDirectory(root, runId);
        coordinator.step();
        coordinator.step();
        assertThrows(SiteArchiveException.class, coordinator::drainArchive);

        // The close stops at the failure and keeps everything it could not write.
        assertThrows(SiteArchiveException.class, coordinator::close);
        assertEquals(1, coordinator.pendingArchiveCount());
        assertEquals(0L, coordinator.lastDurableTickIndex());

        Files.delete(blocked);
        assertTrue(coordinator.retryArchive());

        // The retry had to finish the job itself: the writer thread was already gone.
        assertEquals(0, coordinator.pendingArchiveCount());
        assertTrue(coordinator.lastArchiveFailure().isEmpty());
        assertEquals(2L, coordinator.lastDurableTickIndex());
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_02));
        assertEquals(1L, reader.read(runId, ROOM_01, 0L).lastTickIndex());
        assertEquals(2L, reader.read(runId, ROOM_01, 1L).lastTickIndex());
        // And the close that follows has nothing left to do and says nothing.
        coordinator.close();
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
    }

    @Test
    void restartsOnceTheObstacleToDrainingTheOldRunIsGone(@TempDir Path directory)
            throws IOException {
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = coordinator(directory, root,
                Duration.ofHours(1))) {
            String first = coordinator.history().identity().runId();
            coordinator.step();
            coordinator.step();
            coordinator.drainArchive();
            Path blocked = blockRunDirectory(root, first);

            // The restart cannot drain the run that is ending, so it changes nothing at all.
            assertThrows(SiteArchiveException.class, coordinator::restart);
            assertEquals(SiteRestartFailurePhase.ARCHIVE_PREPARATION,
                    coordinator.lastRestartFailure().orElseThrow().phase());
            assertEquals(first, coordinator.history().identity().runId());
            assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());

            Files.delete(blocked);
            assertTrue(coordinator.retryArchive(), "the pending flush is still there to retry");
            coordinator.restart();

            String second = coordinator.history().identity().runId();
            assertNotEquals(first, second);
            assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
            assertEquals(0, coordinator.history().reducedSize());
            assertEquals(1L, coordinator.step().index());
            coordinator.drainArchive();

            // The run that ended left its two ticks on disk, under its own name, and the new run
            // starts its own periods from scratch.
            SiteArchiveReader reader = new SiteArchiveReader(root);
            assertEquals(List.of(0L), reader.periods(first, ROOM_01));
            assertEquals(2, reader.read(first, ROOM_01, 0L).tickCount());
            assertEquals(first, reader.read(first, ROOM_01, 0L).runId());
            assertEquals(List.of(), reader.periods(second, ROOM_01));
        }
    }

    @Test
    void keepsTheLastConfirmedPairAndTheDurablePointWhenAStepFails(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        FailingCapture probe = new FailingCapture(3L);
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), probe, new SiteHistoryPolicy(2, 4),
                SiteArchivePolicy.under(root, MINUTE))) {
            coordinator.step();
            coordinator.step();
            coordinator.drainArchive();
            DatacenterSiteSnapshot confirmed = coordinator.lastSnapshot().orElseThrow();
            long durable = coordinator.lastDurableTickIndex();
            assertEquals(1L, durable);

            assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

            // Same pair, same instance; nothing queued; the durable point did not move an inch.
            assertSame(confirmed, coordinator.lastSnapshot().orElseThrow());
            assertEquals(2L, coordinator.lastCompletedTick().index());
            assertEquals(2L, coordinator.history().lastRecordedTickIndex());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(durable, coordinator.lastDurableTickIndex());
            assertTrue(coordinator.lastArchiveFailure().isEmpty());
        }
    }

    @Test
    void publishesACompleteFinalPeriodThroughTheSiteWhenItEndsOnTheBoundary(
            @TempDir Path directory) {
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator coordinator = coordinator(directory, root,
                Duration.ofMinutes(4))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 8; tick++) coordinator.step();
        }

        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
        assertTrue(reader.read(runId, ROOM_01, 0L).complete());
        assertTrue(reader.read(runId, ROOM_01, 1L).complete(),
                "the run stopped exactly on the end of the second period");
        assertEquals(4, reader.read(runId, ROOM_01, 1L).tickCount());
        // Both rooms, so the site period is whole.
        assertEquals(List.of(0L, 1L),
                reader.inspect(runId, List.of(ROOM_01, ROOM_02), 0L, 1L).completeSitePeriods());
    }

    @Test
    void stillWritesNothingAndStartsNothingWithTheArchiveOff(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(1, 4))) {
            for (int tick = 0; tick < 3; tick++) coordinator.step();
            coordinator.drainArchive();
            assertFalse(coordinator.retryArchive());
            coordinator.close();
            coordinator.close();
            assertEquals(0L, coordinator.lastDurableTickIndex());
        }
        try (var entries = Files.list(directory)) {
            assertEquals(List.of("scenario"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    // Helpers

    private record FailingCapture(long tick) implements SitePublicationObserver {

        @Override
        public void beforeCapture(RoomCode room, SimulationTick at) {
            if (at.index() == tick && ROOM_01.equals(room))
                throw new IllegalStateException("the capture of " + room.value() + " was lost");
        }
    }

    private static DatacenterSiteCoordinator coordinator(Path directory, Path root,
            Duration periodLength) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        return new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(SEED),
                new SiteHistoryPolicy(2, 4), SiteArchivePolicy.under(root, periodLength));
    }

    private static Path blockRunDirectory(Path root, String runId) throws IOException {
        Files.createDirectories(root);
        Path blocked = root.resolve(SiteArchiveLayout.encode(runId, "runId"));
        Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));
        return blocked;
    }
}

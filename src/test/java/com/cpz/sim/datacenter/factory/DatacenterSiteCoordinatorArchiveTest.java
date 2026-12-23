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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The site and its durable archive together, against a real directory.
 *
 * <h2>How a disk failure is forced, deterministically</h2>
 * <p>By putting a <b>file</b> where the archive expects a room's directory. Every attempt to
 * create that directory then fails, at the same point, every time, with no timing involved and no
 * permission to fiddle with. Removing the file makes the very same retry succeed, which is what
 * the retry test needs.
 *
 * <p>Every wait is {@link DatacenterSiteCoordinator#drainArchive()}, which returns when the queue
 * is empty or raises when the writer has failed. There is no sleep anywhere, and the class carries
 * a timeout so a mistake fails the build instead of hanging it.
 *
 * @author CPZ
 */
@Timeout(60)
class DatacenterSiteCoordinatorArchiveTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // Published in memory is not persisted on disk

    @Test
    void tellsHowFarTheDiskHasGotApartFromHowFarTheSiteHas(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE)) {
            coordinator.step();

            // Tick 1 is confirmed and published in memory, and period 0 is still open on disk.
            assertEquals(1L, coordinator.lastCompletedTick().index());
            assertEquals(1L, coordinator.history().lastRecordedTickIndex());
            coordinator.drainArchive();
            assertEquals(0L, coordinator.lastDurableTickIndex());

            // Tick 2 opens period 1, which is what closes period 0 and sends it to disk.
            coordinator.step();
            coordinator.drainArchive();
            assertEquals(2L, coordinator.lastCompletedTick().index());
            assertEquals(1L, coordinator.lastDurableTickIndex());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertTrue(coordinator.lastArchiveFailure().isEmpty());
            assertTrue(coordinator.archiveEnabled());
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);
        String runId = reader.runs().get(0);
        assertEquals(List.of(ROOM_01, ROOM_02), reader.rooms(runId));
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
    }

    @Test
    void neverQueuesATickTheSiteRefused(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        FailingCapture probe = new FailingCapture(2L);
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), probe, new SiteHistoryPolicy(0, 4),
                SiteArchivePolicy.under(root, MINUTE))) {
            coordinator.step();
            coordinator.drainArchive();

            assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

            // The refused tick reached neither the history nor the queue, and the place it had
            // taken on the durable side went back.
            assertEquals(1L, coordinator.history().lastRecordedTickIndex());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(0L, coordinator.lastDurableTickIndex());
            assertTrue(coordinator.lastArchiveFailure().isEmpty());
        }
    }

    // An asynchronous failure

    @Test
    void stopsTheSiteAtItsNextAdvanceAfterTheWriterFails(@TempDir Path directory)
            throws IOException {
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE);
        blockRoomDirectory(root, runIdOf(coordinator));
        coordinator.step();
        coordinator.step();

        SiteArchiveException drained = assertThrows(SiteArchiveException.class,
                coordinator::drainArchive);
        assertTrue(drained.getMessage().contains("tick"));
        SiteArchiveFailure failure = coordinator.lastArchiveFailure().orElseThrow();
        assertEquals(2L, failure.tickIndex());
        assertEquals(0L, failure.durableTickIndex());
        assertEquals(1, failure.pendingCount());

        DatacenterSiteCoordinationException stopped =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        assertEquals(SiteStepFailurePhase.ARCHIVE_BARRIER, stopped.failure().phase());
        assertEquals(List.of(), stopped.failure().completedRooms());
        assertEquals(List.of(), stopped.failure().capturedRooms());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        // The ticks that were confirmed stay confirmed and the history keeps them.
        assertEquals(2L, coordinator.lastCompletedTick().index());
        assertEquals(2L, coordinator.history().lastRecordedTickIndex());
        assertEquals(1, coordinator.pendingArchiveCount());
        assertThrows(SiteArchiveException.class, coordinator::close);
    }

    @Test
    void writesWhatWasPendingWhenTheObstacleIsGoneAndItIsRetried(@TempDir Path directory)
            throws IOException {
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE)) {
            String runId = runIdOf(coordinator);
            Path blocked = blockRoomDirectory(root, runId);
            coordinator.step();
            coordinator.step();
            assertThrows(SiteArchiveException.class, coordinator::drainArchive);

            Files.delete(blocked);
            assertTrue(coordinator.retryArchive());
            coordinator.drainArchive();

            assertTrue(coordinator.lastArchiveFailure().isEmpty());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(1L, coordinator.lastDurableTickIndex());
            assertFalse(coordinator.retryArchive(), "there was nothing left to retry");
            // The site had failed; a restart is what brings it back, and the archive is healthy.
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state());
            coordinator.step();
            coordinator.drainArchive();
            assertEquals(2L, coordinator.lastDurableTickIndex());
            SiteArchiveReader reader = new SiteArchiveReader(root);
            assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
            assertEquals(1L, reader.read(runId, ROOM_01, 0L).lastTickIndex());
        }
    }

    // Closing

    @Test
    void closesPublishingThePartialPeriodAndStoppingItsThread(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = coordinator(directory, root, Duration.ofHours(1));
        String runId = runIdOf(coordinator);
        for (int tick = 0; tick < 3; tick++) coordinator.step();
        int threadsBefore = archiveThreads();

        coordinator.close();

        assertTrue(coordinator.isClosed());
        assertTrue(archiveThreads() < threadsBefore || threadsBefore == 0);
        SiteArchiveUnit unit = new SiteArchiveReader(root).read(runId, ROOM_01, 0L);
        assertEquals(3, unit.tickCount());
        assertFalse(unit.complete(), "three ticks are not a whole hour");
        // Closing twice does nothing twice, and a closed site neither advances nor restarts.
        coordinator.close();
        assertThrows(IllegalStateException.class, coordinator::step);
        assertThrows(IllegalStateException.class, coordinator::restart);
        assertEquals(3, new SiteArchiveReader(root).read(runId, ROOM_01, 0L).tickCount());
    }

    @Test
    void doesNotEmptyWhatItCouldNotWriteWhenItIsClosed(@TempDir Path directory) throws IOException {
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE);
        String runId = runIdOf(coordinator);
        blockRoomDirectory(root, runId);
        coordinator.step();
        coordinator.step();
        assertThrows(SiteArchiveException.class, coordinator::drainArchive);

        assertThrows(SiteArchiveException.class, coordinator::close);

        // Still unresolved, still pending, and nothing was published to cover it up.
        assertTrue(coordinator.lastArchiveFailure().isPresent());
        assertEquals(1, coordinator.pendingArchiveCount());
        assertTrue(Files.isRegularFile(root.resolve(SiteArchiveLayout.encode(runId, "runId"))));
        assertThrows(SiteArchiveException.class, coordinator::close);
    }

    // Restart

    @Test
    void drainsTheRunThatEndsBeforeOpeningTheOneThatBegins(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = coordinator(directory, root, MINUTE)) {
            String first = runIdOf(coordinator);
            coordinator.step();
            coordinator.step();
            coordinator.step();

            // Restarting with publications still in the queue: they belong to the run that ends.
            coordinator.restart();

            String second = runIdOf(coordinator);
            assertNotEquals(first, second);
            assertEquals(0L, coordinator.lastDurableTickIndex(), "a new run has nothing on disk");
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(0, coordinator.history().reducedSize());
            SiteArchiveReader reader = new SiteArchiveReader(root);
            // Everything of the first run, including its partial period, is on disk under its own
            // name, and nothing of it is under the new one.
            assertEquals(List.of(0L, 1L, 2L), reader.periods(first, ROOM_01));
            assertEquals(List.of(), reader.periods(second, ROOM_01));
            assertEquals(first, reader.read(first, ROOM_01, 2L).runId());

            coordinator.step();
            coordinator.step();
            coordinator.drainArchive();
            assertEquals(List.of(0L), reader.periods(second, ROOM_01));
            assertEquals(List.of(0L, 1L, 2L), reader.periods(first, ROOM_01));
            assertEquals(1L, reader.read(second, ROOM_01, 0L).lastTickIndex());
            assertEquals(second, reader.read(second, ROOM_01, 0L).runId());
        }
    }

    @Test
    void keepsEverythingOfTheOldRunWhenTheArchiveCannotBeDrained(@TempDir Path directory)
            throws IOException {
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = coordinator(directory, root, Duration.ofHours(1));
        String runId = runIdOf(coordinator);
        coordinator.step();
        coordinator.step();
        coordinator.drainArchive();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        SiteHistoryView history = coordinator.history();
        // The partial period can only be published when the restart drains, and that is what this
        // file stops.
        blockRoomDirectory(root, runId);

        assertThrows(SiteArchiveException.class, coordinator::restart);

        assertEquals(SiteRestartFailurePhase.ARCHIVE_PREPARATION,
                coordinator.lastRestartFailure().orElseThrow().phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        // Pair, history and archive are all still the old run's.
        assertSame(published, coordinator.lastSnapshot().orElseThrow());
        assertSame(history, coordinator.history());
        assertEquals(runId, coordinator.history().identity().runId());
        assertEquals(2, coordinator.history().reducedSize());
        assertEquals(2L, coordinator.lastCompletedTick().index());
    }

    // With the archive off

    @Test
    void startsNoThreadAndWritesNoFileWithTheArchiveOff(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        int before = archiveThreads();

        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(1, 4))) {
            assertFalse(coordinator.archiveEnabled());
            assertEquals(before, archiveThreads(), "a site with no archive starts no thread");
            for (int tick = 0; tick < 4; tick++) coordinator.step();
            coordinator.drainArchive();
            coordinator.restart();
            coordinator.step();

            assertEquals(0L, coordinator.lastDurableTickIndex());
            assertEquals(0, coordinator.pendingArchiveCount());
            assertTrue(coordinator.lastArchiveFailure().isEmpty());
            assertFalse(coordinator.retryArchive());
            assertEquals(before, archiveThreads());
        }
        try (var entries = Files.list(directory)) {
            assertEquals(List.of("scenario"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void refusesToAdvanceFromInsideAnAdvanceEvenWithAnArchive(@TempDir Path directory) {
        Path root = directory.resolve("archive");
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        DatacenterSiteCoordinator[] holder = new DatacenterSiteCoordinator[1];
        SitePublicationObserver reentrant = new SitePublicationObserver() {

            @Override
            public void beforeArchiveReservation(SimulationTick tick) {
                if (holder[0] != null) holder[0].step();
            }
        };
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), reentrant, new SiteHistoryPolicy(0, 4),
                SiteArchivePolicy.under(root, MINUTE))) {
            holder[0] = coordinator;

            DatacenterSiteCoordinationException thrown =
                    assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

            assertEquals(SiteStepFailurePhase.ARCHIVE_RESERVATION, thrown.failure().phase());
            assertTrue(thrown.getCause().getMessage().contains("already advancing"));
            assertEquals(0, coordinator.pendingArchiveCount());
            assertEquals(0L, coordinator.history().lastRecordedTickIndex());
            holder[0] = null;
        }
    }

    // Helpers

    /** Fails the capture of the first room at one tick, through the package's internal seam. */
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

    private static String runIdOf(DatacenterSiteCoordinator coordinator) {
        return coordinator.history().identity().runId();
    }

    /** Puts a file where the run's directory must go, so every write of it fails the same way. */
    private static Path blockRoomDirectory(Path root, String runId) throws IOException {
        Files.createDirectories(root);
        Path blocked = root.resolve(SiteArchiveLayout.encode(runId, "runId"));
        Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));
        return blocked;
    }

    private static int archiveThreads() {
        List<Thread> found = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet())
            if ("cpz-site-archive".equals(thread.getName()) && thread.isAlive()) found.add(thread);
        return found.size();
    }
}

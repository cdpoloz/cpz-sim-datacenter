package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The durable point as a promise, not as a high-water mark.
 *
 * <h2>What these tests were written for</h2>
 * <p>A room's unit went down, its directory synchronised, and the durable point moved - while the
 * <b>run configuration</b> beside it had been published with a directory synchronisation that
 * failed and whose outcome nobody kept. Without that file nothing of the run can be reproduced,
 * so the archive had promised something it could not keep. The same held the other way round:
 * a unit found already on disk with exactly the right bytes was reported as durable, although
 * being visible says nothing about whether its name ever reached the device.
 *
 * <p>The durable point means one thing here: the last tick of the <b>continuous prefix</b> of
 * periods that every room has published, with nothing owed to the device and the run
 * configuration down. A later period going down cleanly does not carry an earlier one over the
 * line, and an obligation does not expire because the warning that announced it fell out of a
 * bounded window.
 *
 * <p>The failures are injected through {@link SiteArchiveFileSystem}, the package's internal seam,
 * except the one failure that can be arranged with files: a room directory that is a regular file
 * cannot be created, which is a write failure and not a synchronisation one.
 *
 * @author CPZ
 */
@Timeout(300)
class SiteArchiveDurablePrefixTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // The run configuration

    @Test
    void promisesNothingWhileTheRunConfigurationIsNotOnTheDevice(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 4);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe);
        {
            fixture.feed(archive, 4);

            // The rooms published and their own directories were synchronised.
            assertTrue(fixture.unitExists(ROOM_01, 0L));
            assertTrue(fixture.unitExists(ROOM_02, 0L));
            // The file that says how to reproduce the run did not go down, so nothing of this run
            // is durable, however many whole periods are on disk.
            SiteArchiveWarning warning = archive.warnings().stream()
                    .filter(SiteArchiveWarning::blocksDurability).findFirst().orElseThrow();
            assertEquals(SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED, warning.kind());
            assertEquals(0L, archive.lastDurableTickIndex());
            assertTrue(archive.failure().isEmpty(), "a warning is not a failure");
            // Nothing is taken back from what the owner already confirmed: the ticks were
            // accepted and kept, and what is in doubt is only what the device will remember.
            assertEquals(4L, archive.lastAcceptedTickIndex());
            assertEquals(0, archive.pendingCount());
        }
        // And the run cannot be closed over an obligation nobody resolved.
        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(archive.durabilityOwed());
    }

    @Test
    void saysItOnceAndNotOncePerTick(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 40);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 40);

        // Thirty-nine periods were rotated out and the obligation is one obligation. Repeating
        // its warning on every tick would push everything else out of a bounded window.
        assertEquals(1L, archive.warnings().stream()
                .filter(SiteArchiveWarning::blocksDurability).count());
        assertEquals(0L, archive.droppedWarningCount());
        assertEquals(0L, archive.lastDurableTickIndex());
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void movesOnlyOnceTheConfigurationIsFinallyOnTheDevice(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 6);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        try (SiteDurableArchive archive = fixture.archive(probe)) {
            fixture.feed(archive, 3);
            assertEquals(0L, archive.lastDurableTickIndex());

            probe.allowEverything();
            fixture.feed(archive, 6);

            // The retry got the run directory down, and with it everything that was waiting on it:
            // periods 0 to 4 are whole, so the prefix runs to the last tick of period 4.
            assertEquals(5L, archive.lastDurableTickIndex());
        }
    }

    // The prefix

    @Test
    void doesNotCarryAnEarlierPeriodOverTheLineBecauseALaterOneWentDownCleanly(
            @TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 6);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.roomDirectory(ROOM_01));

        try (SiteDurableArchive archive = fixture.archive(probe)) {
            fixture.feed(archive, 2);
            assertEquals(0L, archive.lastDurableTickIndex(), "period 0 is not on the device");

            // Periods 1 and 2 go down whole while period 0 is still owed. A prefix with a hole in
            // it is not a prefix, so the point does not move for them.
            fixture.feed(archive, 4);
            assertEquals(0L, archive.lastDurableTickIndex());

            probe.allowEverything();
            fixture.feed(archive, 6);
            assertEquals(5L, archive.lastDurableTickIndex(), "the whole prefix at once");
        }
    }

    @Test
    void doesNotTakeAVisibleFileAsAPromise(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 4);
        try (SiteDurableArchive archive = fixture.archive(new Probe())) {
            fixture.feed(archive, 2);
            assertEquals(1L, archive.lastDurableTickIndex());
        }

        // A second writer over the same run finds period 0 already there, with identical content.
        // Finding it proves nobody is putting two different things under one name; it proves
        // nothing about whether that name is on the device, so the directory is synchronised
        // again - and here that still fails.
        Probe second = new Probe();
        second.failSyncOf(fixture.roomDirectory(ROOM_02));
        SiteDurableArchive archive = fixture.archive(second);
        fixture.feed(archive, 2);

        assertEquals(0L, archive.lastDurableTickIndex(),
                "a file that is simply there is not a promise");
        assertTrue(archive.warnings().stream().anyMatch(SiteArchiveWarning::blocksDurability));
        assertTrue(archive.failure().isEmpty(), "identical content is not a conflict");
        assertThrows(SiteArchiveException.class, archive::close);
    }

    // Two rooms, failing in two different ways

    @Test
    void keepsEveryObligationThroughAPartialRetryAndResolvesThemAll(@TempDir Path directory)
            throws IOException {
        Fixture fixture = Fixture.of(directory, 6);
        Probe probe = new Probe();
        // One room cannot be written at all, because its directory is a file; the other writes and
        // cannot be synchronised.
        Path blocked = fixture.blockRoomDirectory(ROOM_02);
        probe.failSyncOf(fixture.roomDirectory(ROOM_01));

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feedWithoutDraining(archive, 2);
        SiteArchiveFailure failure = awaitFailure(archive);

        assertEquals(2L, failure.tickIndex());
        assertEquals(0L, failure.durableTickIndex());
        assertEquals(0L, archive.lastDurableTickIndex());
        assertEquals(1, archive.pendingCount());

        // The write is possible again and the synchronisation still is not. The retry publishes
        // the room that owed a unit, so period 0 is whole - and it is not durable, because the
        // other room's name is still not on the device.
        Files.delete(blocked);
        assertTrue(archive.retry());
        archive.drain();
        assertTrue(fixture.unitExists(ROOM_02, 0L));
        assertEquals(0L, archive.lastDurableTickIndex());
        assertTrue(archive.failure().isEmpty());
        // The warning the first room said before the second one failed was not thrown away with
        // the call that failed.
        assertTrue(archive.warnings().stream().anyMatch(SiteArchiveWarning::blocksDurability),
                "a warning of a failed call must reach the owner anyway");

        // Now everything works, and the obligations behind the prefix are resolved in order.
        probe.allowEverything();
        fixture.feed(archive, 6);
        assertEquals(5L, archive.lastDurableTickIndex());
        archive.close();
    }

    // What does not block, and what is not forgotten

    @Test
    void letsInformativeWarningsPassWithoutBlockingAnything(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 4);
        Probe probe = new Probe();
        probe.usable = 1L;

        try (SiteDurableArchive archive = fixture.archive(probe)) {
            fixture.feed(archive, 4);

            assertFalse(archive.warnings().isEmpty());
            assertTrue(archive.warnings().stream().noneMatch(SiteArchiveWarning::blocksDurability));
            assertEquals(SiteArchiveWarning.Kind.LOW_DISK_SPACE, archive.warnings().get(0).kind());
            // A disk that is filling up is news. It promises nothing away.
            assertEquals(3L, archive.lastDurableTickIndex());
        }
    }

    @Test
    void keepsTheObligationWhenTheWarningWindowHasMovedOn(@TempDir Path directory) {
        int ticks = SiteDurableArchive.WARNING_WINDOW + 30;
        Fixture fixture = Fixture.of(directory, ticks);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.roomDirectory(ROOM_01));
        // Every tick closes a period here, so every tick says the disk is filling up: far more
        // than the window holds, and the blocking warning is long gone from it.
        probe.usable = 1L;

        SiteDurableArchive archive = fixture.archive(probe);
        {
            fixture.feed(archive, ticks);

            assertEquals(SiteDurableArchive.WARNING_WINDOW, archive.warnings().size());
            assertTrue(archive.droppedWarningCount() > 0L);
            assertTrue(archive.warnings().stream().noneMatch(SiteArchiveWarning::blocksDurability),
                    "the window has forgotten it, which is what the window is for");
            // The obligation does not live in that window, so it is still unresolved.
            assertEquals(0L, archive.lastDurableTickIndex(),
                    "recovery state must not be kept in a list that forgets");
        }
        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(archive.durabilityOwed(), "the window forgot it; the archive did not");
    }

    // Closing and restarting

    @Test
    void countsThePartialPeriodItPublishesOnTheWayOut(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        SiteDurableArchive archive = fixture.archive(new Probe());
        fixture.feed(archive, 3);
        assertEquals(2L, archive.lastDurableTickIndex(), "period 2 is still open");

        archive.close();

        // The open period was published, short, and it is on the device like any other.
        assertEquals(3L, archive.lastDurableTickIndex());
        assertTrue(fixture.unitExists(ROOM_01, 2L));
    }

    @Test
    void doesNotPublishThePartialPeriodWhenSomethingIsStillUnresolved(@TempDir Path directory)
            throws IOException {
        Fixture fixture = Fixture.of(directory, 3);
        Path blocked = fixture.blockRoomDirectory(ROOM_02);

        SiteDurableArchive archive = fixture.archive(new Probe());
        fixture.feedWithoutDraining(archive, 2);
        awaitFailure(archive);
        // Closing over an unresolved failure keeps the diagnosis rather than swallowing it.
        assertThrows(SiteArchiveException.class, archive::close);

        // D11: nothing is emptied before somebody has decided what to do about what could not be
        // written, and nothing of it is called durable.
        assertEquals(0L, archive.lastDurableTickIndex());
        assertFalse(fixture.unitExists(ROOM_02, 0L));
        Files.delete(blocked);
    }

    @Test
    void startsWithNoPromiseWhenTheRunIsADifferentOne(@TempDir Path directory) {
        Fixture first = Fixture.of(directory, 3);
        try (SiteDurableArchive archive = first.archive(new Probe())) {
            first.feed(archive, 3);
            assertEquals(2L, archive.lastDurableTickIndex());
        }

        // D12: a restart is a different run on disk, and it inherits no promise from the last one.
        Fixture second = first.asRun("run-durable-2");
        try (SiteDurableArchive archive = second.archive(new Probe())) {
            assertEquals(0L, archive.lastDurableTickIndex());
            second.feed(archive, 1);
            assertEquals(0L, archive.lastDurableTickIndex(), "no period has closed yet");
            second.feed(archive, 2);
            assertEquals(1L, archive.lastDurableTickIndex());
        }
    }

    @Test
    void makesTheOwnerWaitWithoutPromisingAnythingWhileTheQueueIsFull(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 12);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe, 2);
        // More ticks than the queue holds, so the owner waits for the writer more than once.
        fixture.feed(archive, 12);

        assertEquals(0, archive.pendingCount());
        assertEquals(12L, archive.lastAcceptedTickIndex());
        assertEquals(0L, archive.lastDurableTickIndex(),
                "a queue that emptied is not a device that was written to");
        assertThrows(SiteArchiveException.class, archive::close);
    }

    // The archive on its own, with no disk under it

    @Test
    void takesWhatTheSinkSaysAndDoesNotReadDurabilityOutOfThePublications(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        Scripted sink = new Scripted();
        // A whole period, every unit of it confirmed, and a blocking warning about the run
        // configuration: on disk this is a complete hour that nobody could reproduce.
        sink.answer(new SiteArchiveWriteResult(
                List.of(publicationOf(ROOM_01, 0L, 1L), publicationOf(ROOM_02, 0L, 1L)),
                List.of(0L),
                List.of(SiteArchiveWarning.about(SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED,
                        "the run configuration is on the device and its name may not be", null)),
                0L));

        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        fixture.feed(archive, 1);

        assertEquals(0L, archive.lastDurableTickIndex(),
                "confirmed units of a complete period are not a promise by themselves");
        assertEquals(1L, archive.lastAcceptedTickIndex());
        assertTrue(archive.warnings().get(0).blocksDurability());
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void movesAsSoonAsTheSinkSaysTheObligationIsGone(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        Scripted sink = new Scripted();
        sink.answer(new SiteArchiveWriteResult(List.of(publicationOf(ROOM_01, 0L, 1L)),
                List.of(), List.of(), 0L));
        // The obligation was met on a later call, so the prefix the sink states jumps over the
        // period that had been waiting for it.
        sink.answer(new SiteArchiveWriteResult(List.of(publicationOf(ROOM_01, 1L, 2L)),
                List.of(0L, 1L), List.of(), 2L));

        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 4)) {
            fixture.feed(archive, 1);
            assertEquals(0L, archive.lastDurableTickIndex());

            fixture.feed(archive, 2);
            assertEquals(2L, archive.lastDurableTickIndex());
        }
    }

    @Test
    void neverLetsThePromiseGoBackwards(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        Scripted sink = new Scripted();
        sink.answer(new SiteArchiveWriteResult(List.of(publicationOf(ROOM_01, 0L, 1L)),
                List.of(0L), List.of(), 1L));
        // A sink that forgets what it promised cannot make the archive unsay it.
        sink.answer(new SiteArchiveWriteResult(List.of(publicationOf(ROOM_01, 1L, 2L)),
                List.of(1L), List.of(), 0L));

        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        fixture.feed(archive, 2);
        assertEquals(1L, archive.lastDurableTickIndex());
        // The sink still says it owes tick 2, so the close refuses - without ever unsaying 1.
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(1L, archive.lastDurableTickIndex());
    }

    // Helpers

    private static SiteArchivePublication publicationOf(RoomCode room, long period, long tick) {
        return new SiteArchivePublication(room, period, Path.of("unit-" + period + ".csv.gz"),
                tick, tick, 1, true, 10L, 100L, false, true);
    }

    /** A sink with no disk under it that answers whatever the test wrote down for it. */
    private static final class Scripted implements SiteArchiveSink {

        private final List<SiteArchiveWriteResult> answers = new ArrayList<>();
        private int given;

        private void answer(SiteArchiveWriteResult result) {
            answers.add(result);
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
            return given < answers.size() ? answers.get(given++) : SiteArchiveWriteResult.nothing();
        }

        @Override
        public SiteArchiveWriteResult closeAndFlush() {
            return SiteArchiveWriteResult.nothing();
        }
    }

    private static SiteArchiveFailure awaitFailure(SiteDurableArchive archive) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30L);
        while (System.nanoTime() < deadline) {
            if (archive.failure().isPresent()) return archive.failure().orElseThrow();
            try {
                TimeUnit.MILLISECONDS.sleep(1L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
        throw new AssertionError("the writer never reported its failure");
    }

    /** Refuses to synchronise the directories it is told to, and answers the free space. */
    private static final class Probe implements SiteArchiveFileSystem {

        private final List<Path> refused = new CopyOnWriteArrayList<>();
        private volatile long usable = Long.MAX_VALUE;

        private void failSyncOf(Path directory) {
            refused.add(directory);
        }

        private void allowEverything() {
            refused.clear();
        }

        @Override
        public long usableBytes(Path directory) {
            return usable;
        }

        @Override
        public void syncDirectory(Path directory) throws IOException {
            if (refused.contains(directory))
                throw new IOException("this directory will not be synchronised: " + directory);
            SiteArchiveFileSystem.REAL.syncDirectory(directory);
        }
    }

    /**
     * One real run's publications, produced once with the archive off, and fed to the archive
     * under test tick by tick from wherever the last call left off.
     */
    private static final class Fixture {

        private final DatacenterSiteDefinition site;
        private final Path root;
        private final String runId;
        private final List<DatacenterSiteSnapshot> publications;
        private int fed;

        private Fixture(DatacenterSiteDefinition site, Path root, String runId,
                List<DatacenterSiteSnapshot> publications) {
            this.site = site;
            this.root = root;
            this.runId = runId;
            this.publications = publications;
        }

        private static Fixture of(Path directory, int ticks) {
            DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
            List<DatacenterSiteSnapshot> publications = new ArrayList<>(ticks);
            try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                    RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 1))) {
                for (int tick = 0; tick < ticks; tick++) {
                    coordinator.step();
                    publications.add(coordinator.lastSnapshot().orElseThrow());
                }
            }
            return new Fixture(site, directory.resolve("archive"), "run-durable",
                    List.copyOf(publications));
        }

        /** The same run's publications written as a different run, which is what a restart is. */
        private Fixture asRun(String otherRunId) {
            return new Fixture(site, root, otherRunId, publications);
        }

        private SiteDurableArchive archive(Probe probe) {
            return archive(probe, 8);
        }

        private SiteDurableArchive archive(Probe probe, int queueCapacity) {
            SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, runId);
            fed = 0;
            // One period per tick, so every tick closes one and the prefix is easy to read.
            return new SiteDurableArchive(new SiteArchiveWriter(site, identity,
                    RoomSeedPolicy.of(SEED), SiteArchivePolicy.under(root, MINUTE), probe),
                    queueCapacity);
        }

        /** Feeds up to the given tick count, from wherever the last call stopped. */
        private void feed(SiteDurableArchive archive, int upToTick) {
            feedWithoutDraining(archive, upToTick);
            archive.drain();
        }

        private void feedWithoutDraining(SiteDurableArchive archive, int upToTick) {
            while (fed < upToTick) {
                archive.reserve();
                archive.publish(publications.get(fed++));
            }
        }

        /** Puts a regular file where a room's directory has to go, so it cannot be written. */
        private Path blockRoomDirectory(RoomCode room) throws IOException {
            Path blocked = roomDirectory(room);
            Files.createDirectories(blocked.getParent());
            Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));
            return blocked;
        }

        private Path runDirectory() {
            return SiteArchiveLayout.runDirectory(root, runId);
        }

        private Path roomDirectory(RoomCode room) {
            return SiteArchiveLayout.roomDirectory(root, runId, room);
        }

        private boolean unitExists(RoomCode room, long period) {
            return Files.isRegularFile(SiteArchiveLayout.unitFile(root, runId, room, period));
        }
    }
}

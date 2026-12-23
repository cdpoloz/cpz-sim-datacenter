package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A close that cannot keep its word has to say so.
 *
 * <h2>The defect this class was written for</h2>
 * <p>The archive flushed its open period, the sink answered that a directory entry was still not
 * on the device, and the close <b>ended normally</b>. The run looked finished. It was not: the
 * last names of it might not survive a crash, and nothing said so after the warning window had
 * moved on. Worse, there was no way back - {@code retry()} answered {@code false} because there
 * was no failure to retry, and a second close never reached the sink again, so a directory that
 * was one successful {@code fsync} away from being whole stayed owed for ever.
 *
 * <p>Two rules fix it. A close only finishes when the durable prefix covers every tick the archive
 * accepted; and asking for an owed name again needs no tick, no queue and no writer thread, so the
 * owner can always resolve it and close properly afterwards.
 *
 * @author CPZ
 */
@Timeout(300)
class SiteArchiveCloseDebtTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // The archive on its own, with a sink whose answers the test writes

    @Test
    void refusesToFinishACloseThatStillOwesAName(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 1);
        Owing sink = new Owing();

        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        fixture.feed(archive, 1);
        assertEquals(1L, archive.lastAcceptedTickIndex());

        // The unit of the room is published and the run configuration's name is not on the device.
        SiteArchiveException refused = assertThrows(SiteArchiveException.class, archive::close);

        assertTrue(refused.getMessage().contains("1"), refused.getMessage());
        assertTrue(archive.failure().isPresent(), "the diagnosis has to survive the close");
        assertEquals(1L, archive.failure().orElseThrow().tickIndex());
        assertEquals(0L, archive.failure().orElseThrow().durableTickIndex());
        assertEquals(0L, archive.lastDurableTickIndex());
        assertEquals(1, sink.flushes.get(), "the open period went down exactly once");
        assertFalse(archive.writerRunning(), "the thread is stopped whatever the close decides");
    }

    @Test
    void letsTheOwnerRetryWithAnEmptyQueueAndNoWriterThread(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 1);
        Owing sink = new Owing();

        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        fixture.feed(archive, 1);
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(0, archive.pendingCount(), "nothing is queued; the name is what is owed");

        // The system is put right and the owner asks again. There is no tick to write, nothing in
        // the queue and no thread left: the only thing missing is one directory entry.
        sink.owes = false;
        assertTrue(archive.retry());

        assertEquals(1L, archive.lastDurableTickIndex());
        assertTrue(archive.failure().isEmpty());
        assertTrue(sink.durabilityRetries.get() >= 1, "the retry has to reach the sink");
        assertEquals(1, sink.flushes.get(), "and must not publish the open period twice");
        // And now the close has nothing left to refuse.
        archive.close();
        assertEquals(1, sink.flushes.get());
    }

    @Test
    void keepsSayingSoWhileTheNameIsStillOwed(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 1);
        Owing sink = new Owing();

        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        fixture.feed(archive, 1);
        assertThrows(SiteArchiveException.class, archive::close);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertTrue(archive.retry(), "there is a failure to retry");
            assertTrue(archive.failure().isPresent(),
                    "a retry that resolved nothing cannot leave the owner with no diagnosis");
            assertEquals(0L, archive.lastDurableTickIndex());
            assertThrows(SiteArchiveException.class, archive::close);
        }
        assertEquals(1, sink.flushes.get(), "no amount of retrying publishes anything twice");
    }

    @Test
    void closesCleanlyWhenTheOnlyThingToSayIsInformative(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 1);
        Owing sink = new Owing();
        sink.owes = false;
        sink.informative = true;

        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 4)) {
            fixture.feed(archive, 1);
        }

        // A disk that is filling up is news, and news does not stop a close.
        assertEquals(1, sink.flushes.get());
    }

    // The real writer, with the two operations a test can make fail

    @Test
    void aCloseCannotFinishWhileTheRunConfigurationIsNotOnTheDevice(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 2);
        assertThrows(SiteArchiveException.class, archive::close);

        assertEquals(0L, archive.lastDurableTickIndex());
        assertTrue(fixture.unitExists(ROOM_01, 0L), "the units are on disk all the same");
    }

    @Test
    void aCloseCannotFinishWhileOneRoomStillOwesItsName(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 2);
        assertThrows(SiteArchiveException.class, archive::close);

        assertEquals(0L, archive.lastDurableTickIndex());
        assertEquals(2L, archive.lastAcceptedTickIndex());
        assertTrue(fixture.unitExists(ROOM_02, 0L));
    }

    @Test
    void recoversTheWholeRunOnceTheSystemIsRestored(@TempDir Path directory) throws IOException {
        Fixture fixture = Fixture.of(directory, 3);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 3);
        assertThrows(SiteArchiveException.class, archive::close);
        Map<String, String> onDisk = fixture.digestOfEveryFile();

        probe.allowEverything();
        assertTrue(archive.retry());

        // Durable, accepted and the last confirmed tick of this run are one number again.
        assertEquals(3L, archive.lastDurableTickIndex());
        assertEquals(3L, archive.lastAcceptedTickIndex());
        assertEquals(0, archive.pendingCount());
        assertTrue(archive.failure().isEmpty());
        assertFalse(archive.writerRunning(), "no orphan thread is left behind");
        // Nothing was written a second time: the only thing missing was a name.
        assertEquals(onDisk, fixture.digestOfEveryFile());
        archive.close();
        assertEquals(onDisk, fixture.digestOfEveryFile());

        SiteArchiveReader reader = new SiteArchiveReader(fixture.root);
        assertEquals(List.of(0L, 1L, 2L), reader.periods(fixture.runId, ROOM_01));
        assertEquals(List.of(0L, 1L, 2L), reader.periods(fixture.runId, ROOM_02));
    }

    @Test
    void takesNoFurtherTickAfterACloseThatCouldNotFinish(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 3);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 2);
        assertThrows(SiteArchiveException.class, archive::close);

        // A site that is closed stays closed: a failed close is not a way back into the run.
        assertThrows(SiteArchiveException.class, archive::reserve);
        assertEquals(2L, archive.lastAcceptedTickIndex());
    }

    @Test
    void repeatsTheSameRefusalOnEveryCloseUntilItIsResolved(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.runDirectory());

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 2);
        for (int attempt = 0; attempt < 3; attempt++)
            assertThrows(SiteArchiveException.class, archive::close);

        assertEquals(0L, archive.lastDurableTickIndex());
        assertTrue(archive.failure().isPresent());
        probe.allowEverything();
        assertTrue(archive.retry());
        archive.close();
        assertEquals(2L, archive.lastDurableTickIndex());
    }

    @Test
    void stillRefusesAfterACloseThatWasInterrupted(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 2);
        Probe probe = new Probe();
        probe.failSyncOf(fixture.roomDirectory(ROOM_01));

        SiteDurableArchive archive = fixture.archive(probe);
        fixture.feed(archive, 2);

        // An interrupted close leaves the writer where it was and says so rather than pretending.
        Thread.currentThread().interrupt();
        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(Thread.interrupted(), "the interrupt is passed on, not swallowed");

        // The close that follows finishes the join and finds the obligation that was always there.
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(0L, archive.lastDurableTickIndex());
        assertTrue(archive.durabilityOwed());

        probe.allowEverything();
        assertTrue(archive.retry());
        archive.close();
        assertEquals(2L, archive.lastDurableTickIndex());
        assertFalse(archive.durabilityOwed());
    }

    // Helpers

    /** A sink with no disk under it that owes a name until the test says otherwise. */
    private static final class Owing implements SiteArchiveSink {

        private final AtomicInteger flushes = new AtomicInteger();
        private final AtomicInteger durabilityRetries = new AtomicInteger();
        private volatile boolean owes = true;
        private volatile boolean informative;
        private volatile long accepted;

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
            accepted = snapshot.tick().index();
            // The period is still open, so nothing is durable yet either way.
            return new SiteArchiveWriteResult(List.of(), List.of(), List.of(), 0L);
        }

        @Override
        public SiteArchiveWriteResult closeAndFlush() {
            flushes.incrementAndGet();
            return state();
        }

        @Override
        public SiteArchiveWriteResult retryDurability() {
            durabilityRetries.incrementAndGet();
            return state();
        }

        private SiteArchiveWriteResult state() {
            List<SiteArchiveWarning> warnings = new ArrayList<>();
            if (owes) warnings.add(SiteArchiveWarning.about(
                    SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED,
                    "the run configuration is on the device and its name may not be", null));
            if (informative) warnings.add(SiteArchiveWarning.about(
                    SiteArchiveWarning.Kind.LOW_DISK_SPACE,
                    "the destination is running out of room; the archive never purges anything",
                    null));
            return new SiteArchiveWriteResult(
                    List.of(new SiteArchivePublication(ROOM_01, 0L, Path.of("period-000000.csv.gz"),
                            accepted, accepted, 1, false, 10L, 100L, false, !owes)),
                    List.of(0L), warnings, owes ? 0L : accepted);
        }
    }

    /** Refuses to synchronise the directories it is told to. */
    private static final class Probe implements SiteArchiveFileSystem {

        private final List<Path> refused = new CopyOnWriteArrayList<>();

        private void failSyncOf(Path directory) {
            refused.add(directory);
        }

        private void allowEverything() {
            refused.clear();
        }

        @Override
        public void syncDirectory(Path directory) throws IOException {
            if (refused.contains(directory))
                throw new IOException("this directory will not be synchronised: " + directory);
            SiteArchiveFileSystem.REAL.syncDirectory(directory);
        }
    }

    /** One real run's publications, produced once with the archive off. */
    private static final class Fixture {

        private final DatacenterSiteDefinition site;
        private final Path root;
        private final String runId = "run-close-debt";
        private final List<DatacenterSiteSnapshot> publications;
        private int fed;

        private Fixture(DatacenterSiteDefinition site, Path root,
                List<DatacenterSiteSnapshot> publications) {
            this.site = site;
            this.root = root;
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
            return new Fixture(site, directory.resolve("archive"), List.copyOf(publications));
        }

        private SiteDurableArchive archive(Probe probe) {
            SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, runId);
            // One period per tick, so every tick closes one.
            return new SiteDurableArchive(new SiteArchiveWriter(site, identity,
                    RoomSeedPolicy.of(SEED), SiteArchivePolicy.under(root, MINUTE), probe), 8);
        }

        private void feed(SiteDurableArchive archive, int upToTick) {
            while (fed < upToTick) {
                archive.reserve();
                archive.publish(publications.get(fed++));
            }
            archive.drain();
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

        /** Every file under the archive and what is in it, to prove nothing was rewritten. */
        private Map<String, String> digestOfEveryFile() throws IOException {
            Map<String, String> digests = new LinkedHashMap<>();
            try (var files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList())
                    digests.put(root.relativize(file).toString(), digestOf(file));
            }
            return digests;
        }

        private static String digestOf(Path file) throws IOException {
            try {
                return HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }
}

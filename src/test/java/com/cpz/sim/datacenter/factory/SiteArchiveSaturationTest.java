package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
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
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a writer does when it can no longer follow another period.
 *
 * <h2>Why this is a stop and not a shrug</h2>
 * <p>The writer follows every period that has not settled, and that is bounded: a run that owes
 * the device for ever must not grow a map for ever. What was wrong before was the answer at the
 * bound. The writer used to stop <b>following</b> periods and keep writing them, which left units
 * on disk it could never account for and froze the durable point for the rest of the run - for
 * good, with no way back.
 *
 * <p>Now the bound is a reason to stop <b>writing</b>, after one last attempt to settle what is
 * owed. It is the controlled stop of D11, not the ordinary queue wait of D9: nothing is written,
 * nothing is lost, the publication stays at the head of the queue, the owner hears about it at its
 * next barrier, and settling the obligation lets the run carry on from exactly where it stopped.
 *
 * <p>The real bound is {@value SiteArchiveWriter#UNSETTLED_PERIOD_LIMIT}, and the three
 * regressions below are at it. The rest use a writer built with a smaller one, which is the same
 * code reaching the same state in a fraction of the time.
 *
 * @author CPZ
 */
@Timeout(300)
class SiteArchiveSaturationTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // At the real bound

    @Test
    void followsUpToTheBoundStopsAtTheOneAfterItAndCarriesOnWhenItCan(@TempDir Path directory) {
        int limit = SiteArchiveWriter.UNSETTLED_PERIOD_LIMIT;
        // One period per tick, so tick T publishes period T-2 and K ticks leave K-1 unsettled.
        Fixture fixture = Fixture.of(directory, limit + 3);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_01));

        SiteArchiveWriter writer = fixture.writer(limit);
        // 1,023 periods published and none of them settled: one short of the bound, and the
        // writer is still following every single one.
        fixture.offer(writer, limit);
        assertEquals(limit - 1, writer.unfinishedPeriodCount());
        assertEquals(0L, writer.durableTickIndex());
        assertTrue(fixture.unitExists(ROOM_01, limit - 2L));

        // One more tick: exactly the bound, reached and not passed.
        fixture.offerOne(writer, limit);
        assertEquals(limit, writer.unfinishedPeriodCount());
        assertTrue(fixture.unitExists(ROOM_01, limit - 1L));

        // And the tick that would close period 1,024 cannot be taken at all: a period nobody
        // follows is a period nobody can ever promise.
        SiteArchiveException refused = assertThrows(SiteArchiveException.class,
                () -> fixture.offerOne(writer, limit + 1));

        assertTrue(refused.getMessage().contains(String.valueOf(limit)), refused.getMessage());
        assertEquals(limit, writer.unfinishedPeriodCount(), "still exactly the bound");
        assertFalse(fixture.unitExists(ROOM_01, limit), "nothing of it is on disk");
        assertFalse(fixture.unitExists(ROOM_02, limit));
        assertEquals(2, writer.openPeriods().size(), "both rooms keep what they were holding");

        // The device takes the names it was owed, so every period behind the stop settles at once
        // and the prefix runs the whole way.
        fixture.probe.allowEverything();
        fixture.offerOne(writer, limit + 1);

        assertEquals(limit + 1L, writer.durableTickIndex());
        assertEquals(0, writer.unfinishedPeriodCount(),
                "every period it was following has settled, the one it just wrote included");
        assertEquals(0, writer.owedDirectorySyncCount());
        assertTrue(fixture.unitExists(ROOM_01, limit), "the refused period is written now");
        // And it keeps going.
        fixture.offerOne(writer, limit + 2);
        assertEquals(limit + 2L, writer.durableTickIndex());
        writer.closeAndFlush();
    }

    // The same state, reached with a writer that follows fewer periods

    @Test
    void stopsTheArchiveWithEverythingKeptWhereItWas(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 8);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive archive = fixture.archive(4, 8);
        fixture.feed(archive, 6);
        SiteArchiveFailure failure = awaitFailure(archive);

        // D11, not D9: the queue has room and the owner is not waiting for anything.
        assertEquals(6L, failure.tickIndex());
        assertEquals(0L, failure.durableTickIndex());
        assertEquals(1, archive.pendingCount(), "the publication it stopped on is kept");
        assertTrue(failure.causeMessage().orElseThrow().contains("following 4 periods"),
                failure.describe());
        // Everything written before the stop is untouched, and nothing of the refused period is
        // there at all.
        for (long period = 0L; period < 4L; period++) {
            assertTrue(fixture.unitExists(ROOM_01, period));
            assertTrue(fixture.unitExists(ROOM_02, period));
        }
        assertFalse(fixture.unitExists(ROOM_01, 4L));
        assertFalse(fixture.unitExists(ROOM_02, 4L));
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void keepsTheSameDiagnosisWhileNothingHasChanged(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 8);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive archive = fixture.archive(4, 8);
        fixture.feed(archive, 6);
        awaitFailure(archive);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertTrue(archive.retry());
            SiteArchiveFailure again = awaitFailure(archive);
            assertEquals(6L, again.tickIndex());
            assertEquals(1, archive.pendingCount(), "nothing is written and nothing is dropped");
        }
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void drainsEverythingItHeldOnceTheObligationIsSettled(@TempDir Path directory)
            throws IOException {
        Fixture fixture = Fixture.of(directory, 8);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive archive = fixture.archive(4, 8);
        fixture.feed(archive, 7);
        awaitFailure(archive);
        assertTrue(archive.pendingCount() >= 1);

        fixture.probe.allowEverything();
        assertTrue(archive.retry());
        archive.drain();

        // Everything that was waiting is on disk, in order, written once.
        assertEquals(0, archive.pendingCount());
        assertEquals(7L, archive.lastAcceptedTickIndex());
        assertEquals(6L, archive.lastDurableTickIndex(), "period 6 is still open");
        assertTrue(archive.failure().isEmpty());
        archive.close();
        assertEquals(7L, archive.lastDurableTickIndex(), "and the close publishes the last one");
        SiteArchiveReader reader = new SiteArchiveReader(fixture.root);
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 6L), reader.periods(fixture.runId, ROOM_01));
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 6L), reader.periods(fixture.runId, ROOM_02));
        assertTrue(reader.inspect(fixture.runId, List.of(ROOM_01, ROOM_02), 0L, 6L).isClean());
    }

    @Test
    void cannotBeFlushedShutEitherWhileItIsSaturated(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 8);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteArchiveWriter writer = fixture.writer(4);
        fixture.offer(writer, 5);
        assertEquals(4, writer.unfinishedPeriodCount());

        // Closing publishes the open period, which is one this writer cannot follow, so the close
        // refuses for the same reason an advance would - and keeps every block it was holding.
        SiteArchiveException refused = assertThrows(SiteArchiveException.class,
                writer::closeAndFlush);
        assertTrue(refused.getMessage().contains("following 4 periods"), refused.getMessage());
        assertEquals(2, writer.openPeriods().size());
        assertFalse(fixture.unitExists(ROOM_01, 4L));

        // Settled, the same close finishes and writes exactly what was waiting.
        fixture.probe.allowEverything();
        writer.closeAndFlush();
        assertEquals(5L, writer.durableTickIndex());
        assertTrue(fixture.unitExists(ROOM_01, 4L));
        assertTrue(fixture.unitExists(ROOM_02, 4L));
    }

    @Test
    void wakesAnOwnerThatIsWaitingForRoomInTheQueue(@TempDir Path directory)
            throws InterruptedException {
        Fixture fixture = Fixture.of(directory, 10);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));
        // One place in the queue, so the owner is made to wait almost at once.
        SiteDurableArchive archive = fixture.archive(4, 1);

        AtomicReference<RuntimeException> raised = new AtomicReference<>();
        Thread owner = new Thread(() -> {
            try {
                for (int tick = 0; tick < 10; tick++) {
                    archive.reserve();
                    archive.publish(fixture.publications.get(tick));
                }
            } catch (RuntimeException stopped) {
                raised.set(stopped);
            }
        }, "owner");
        owner.start();
        owner.join(TimeUnit.SECONDS.toMillis(60L));

        // No infinite wait: the saturated writer's failure woke it and told it why.
        assertFalse(owner.isAlive(), "a saturated archive must never leave the owner waiting");
        assertNotNull(raised.get(), "and it must say what happened rather than carry on");
        assertTrue(raised.get().getMessage().contains("following 4 periods"),
                raised.get().getMessage());
        assertTrue(archive.failure().isPresent());
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void letsTheNextRunStartCleanOnceTheOldOneIsSettled(@TempDir Path directory) {
        Fixture fixture = Fixture.of(directory, 8);
        fixture.probe.failSyncOf(fixture.roomDirectory(ROOM_02));

        SiteDurableArchive first = fixture.archive(4, 8);
        fixture.feed(first, 6);
        awaitFailure(first);
        // A run that still owes cannot be left behind: its close refuses, which is what stops a
        // restart from replacing it.
        assertThrows(SiteArchiveException.class, first::close);

        fixture.probe.allowEverything();
        assertTrue(first.retry());
        first.drain();
        first.close();
        assertEquals(6L, first.lastDurableTickIndex());

        // The run that follows is a different one on disk and starts with nothing owed.
        Fixture next = fixture.asRun("run-saturation-2");
        try (SiteDurableArchive second = next.archive(4, 8)) {
            next.feed(second, 3);
            second.drain();
            assertEquals(2L, second.lastDurableTickIndex());
            assertEquals(0, second.pendingCount());
        }
    }

    // Helpers

    private static SiteArchiveFailure awaitFailure(SiteDurableArchive archive) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L);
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
        private final String runId;
        private final List<DatacenterSiteSnapshot> publications;
        private final Probe probe = new Probe();
        private int fed;
        private int offered;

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
            return new Fixture(site, directory.resolve("archive"), "run-saturation",
                    List.copyOf(publications));
        }

        private Fixture asRun(String otherRunId) {
            return new Fixture(site, root, otherRunId, publications);
        }

        private SiteArchiveWriter writer(int unsettledPeriodLimit) {
            // One period per tick, so every tick closes one and the bound is reached in as many
            // ticks as it names.
            return new SiteArchiveWriter(site, SiteSeriesIdentity.of(site, MINUTE, runId),
                    RoomSeedPolicy.of(SEED), SiteArchivePolicy.under(root, MINUTE), probe,
                    unsettledPeriodLimit);
        }

        private SiteDurableArchive archive(int unsettledPeriodLimit, int queueCapacity) {
            return new SiteDurableArchive(writer(unsettledPeriodLimit), queueCapacity);
        }

        private void offer(SiteArchiveWriter writer, int upToTick) {
            while (offered < upToTick) writer.offer(publications.get(offered++));
        }

        private void offerOne(SiteArchiveWriter writer, int index) {
            writer.offer(publications.get(index));
            offered = Math.max(offered, index + 1);
        }

        private void feed(SiteDurableArchive archive, int upToTick) {
            while (fed < upToTick) {
                try {
                    archive.reserve();
                } catch (SiteArchiveException stopped) {
                    return;
                }
                archive.publish(publications.get(fed++));
            }
        }

        private Path roomDirectory(RoomCode room) {
            return SiteArchiveLayout.roomDirectory(root, runId, room);
        }

        private boolean unitExists(RoomCode room, long period) {
            return Files.isRegularFile(SiteArchiveLayout.unitFile(root, runId, room, period));
        }
    }
}

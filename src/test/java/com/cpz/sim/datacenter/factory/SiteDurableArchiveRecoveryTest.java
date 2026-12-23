package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a retry after a close has to actually do, and what a close that cannot finish has to say.
 *
 * <h2>The defect this class was written for</h2>
 * <p>A close that stops at a failure joins the writer thread and leaves the work queued, which is
 * right. A retry after that point used to clear the failure, signal two conditions nobody was
 * listening on any more - the writer was gone - and answer {@code true}. The next close then found
 * no failure left to report and returned in silence, with the publication still in the queue and
 * nothing on disk. The caller was told the archive had closed cleanly while a confirmed tick was
 * being dropped.
 *
 * <p>So a retry has to be <b>effective</b>: with the writer gone there is nobody else to finish
 * the work, and the calling thread finishes it. If it cannot, the close that follows has to fail
 * where anyone can see it, keeping the pending work and the diagnosis.
 *
 * <p>Nothing here sleeps. Every wait is a latch, a blocking-queue poll or a semaphore with a hard
 * timeout, and the class carries a timeout so a mistake fails the build rather than hanging it.
 *
 * @author CPZ
 */
@Timeout(60)
class SiteDurableArchiveRecoveryTest {

    private static final long TIMEOUT_SECONDS = 10L;
    private static final RoomCode ROOM_01 = SiteAggregateFixtures.ROOM_01;
    private static final DatacenterSiteDefinition SITE =
            SiteAggregateFixtures.siteDefinition(ROOM_01);

    // The regression

    @Test
    void deliversThePendingPublicationWhenARetryFollowsAClose() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.failFirstOfferOf(1L);
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        awaitFailure(archive);

        // The first close stops at the failure: it keeps the work and says so.
        SiteArchiveException stopped = assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(stopped.getMessage().contains("tick 1"));
        assertEquals(1, archive.pendingCount());
        assertEquals(0L, archive.lastAcceptedTickIndex());
        assertFalse(archive.writerRunning(), "the writer thread must be gone after a close");

        assertTrue(archive.retry(), "there was a failure to retry");

        // The retry has to have finished the work, because nothing else will.
        assertEquals(0, archive.pendingCount());
        assertEquals(1L, archive.lastAcceptedTickIndex());
        assertEquals(List.of(1L), sink.accepted());
        assertTrue(archive.failure().isEmpty());
        assertEquals(1, sink.closeCalls(), "the sink is flushed once, when it finally can be");
        assertFalse(archive.writerRunning(), "no thread is started again to do it");

        // And the close that follows is the silent one, this time truthfully.
        archive.close();
        assertEquals(0, archive.pendingCount());
        assertEquals(1, sink.closeCalls());
    }

    @Test
    void keepsFailingVisiblyWhileTheObstacleIsStillThere() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.alwaysFailOffers();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        awaitFailure(archive);
        assertThrows(SiteArchiveException.class, archive::close);

        assertTrue(archive.retry());

        // The retry tried and failed again: the work and the diagnosis are both still here.
        assertEquals(1, archive.pendingCount());
        assertEquals(0L, archive.lastAcceptedTickIndex());
        SiteArchiveFailure failure = archive.failure().orElseThrow();
        assertEquals(1L, failure.tickIndex());
        assertEquals(0L, failure.durableTickIndex());
        assertEquals(1, failure.pendingCount());
        // Every close from here on fails where it can be seen, and never flushes a partial period
        // over a failure nobody resolved.
        for (int round = 0; round < 3; round++) {
            assertThrows(SiteArchiveException.class, archive::close);
            assertEquals(1, archive.pendingCount());
            assertEquals(0, sink.closeCalls());
        }
    }

    @Test
    void finishesEverythingThatWasQueuedBehindTheFailureToo() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.holdOffers();
        sink.failFirstOfferOf(1L);
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        // All three are queued while the sink is held, so the failure of the first one has two
        // publications waiting behind it when it happens.
        for (long tick = 1L; tick <= 3L; tick++) {
            archive.reserve();
            archive.publish(snapshot(tick));
        }
        assertEquals(1L, sink.entered().poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        sink.letOffersThrough(16);
        awaitFailure(archive);
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(3, archive.pendingCount());

        assertTrue(archive.retry());

        assertEquals(0, archive.pendingCount());
        assertEquals(3L, archive.lastAcceptedTickIndex());
        // Each tick reached the sink once, in order, except the one that failed, which was
        // offered a second time and accepted exactly once.
        assertEquals(List.of(1L, 2L, 3L), sink.accepted());
        assertEquals(List.of(1L, 1L, 2L, 3L), sink.offered());
    }

    @Test
    void retriesAFinalFlushThatFailedWithoutLosingTheOpenPeriod() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.failNextClose();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));

        SiteArchiveException stopped = assertThrows(SiteArchiveException.class, archive::close);

        assertTrue(stopped.getMessage().contains("closing"));
        assertEquals(List.of(1L), sink.accepted(), "the tick itself was written");
        assertEquals(0, archive.pendingCount());
        assertEquals(1, sink.closeCalls());
        assertTrue(archive.failure().isPresent());

        assertTrue(archive.retry());

        // The flush is attempted again and this time it works.
        assertEquals(2, sink.closeCalls());
        assertTrue(archive.failure().isEmpty());
        archive.close();
        assertEquals(2, sink.closeCalls(), "and it is not attempted a third time");
    }

    @Test
    void neverMovesTheDurablePointForAPublicationItCouldNotWrite() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.failFirstOfferOf(2L);
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        archive.drain();
        assertEquals(1L, archive.lastDurableTickIndex());

        archive.reserve();
        archive.publish(snapshot(2L));
        awaitFailure(archive);

        // Tick 2 failed, so the durable point stays where tick 1 left it.
        assertEquals(1L, archive.lastDurableTickIndex());
        assertEquals(1L, archive.lastAcceptedTickIndex());
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(1L, archive.lastDurableTickIndex());
        assertTrue(archive.retry());
        assertEquals(2L, archive.lastDurableTickIndex());
    }

    @Test
    void takesNoFurtherPublicationAfterACloseHoweverTheRetryWent() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.failFirstOfferOf(1L);
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        awaitFailure(archive);
        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(archive.retry());

        SiteArchiveException refused = assertThrows(SiteArchiveException.class, archive::reserve);

        assertTrue(refused.getMessage().contains("closed"));
        assertTrue(archive.isClosed());
        assertFalse(archive.retry(), "there is nothing left to retry");
    }

    @Test
    void makesTheOwnerWaitOnAFullQueueAndStillRecoversAfterTheFailure()
            throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.holdOffers();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 2);
        archive.reserve();
        archive.publish(snapshot(1L));
        assertEquals(1L, sink.entered().poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        archive.reserve();
        archive.publish(snapshot(2L));

        CountDownLatch reserved = new CountDownLatch(1);
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        Thread owner = new Thread(() -> {
            try {
                archive.reserve();
            } catch (RuntimeException failure) {
                thrown.set(failure);
            } finally {
                reserved.countDown();
            }
        }, "owner");
        owner.start();
        assertTrue(parks(owner), "a full queue makes the owner wait, not spin");

        // The held offer fails; the owner waiting for room must be woken rather than left there.
        sink.failFirstOfferOf(1L);
        sink.letOffersThrough(8);
        assertTrue(reserved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        owner.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertNotNull(thrown.get());
        archive.releaseReservation();

        assertThrows(SiteArchiveException.class, archive::close);
        assertTrue(archive.retry());
        assertEquals(0, archive.pendingCount());
        assertEquals(List.of(1L, 2L), sink.accepted());
    }

    @Test
    void queuesNothingForAReservationThatWasGivenBackInstead() throws InterruptedException {
        CountingSink sink = new CountingSink();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 2);
        archive.reserve();
        archive.releaseReservation();
        archive.reserve();
        archive.publish(snapshot(1L));
        archive.drain();

        assertEquals(List.of(1L), sink.accepted());
        assertEquals(0, archive.pendingCount());
        archive.close();
        assertEquals(1, sink.closeCalls());
    }

    @Test
    void reportsAnInterruptedCloseAndKeepsTheWorkForWhoeverComesBack() throws InterruptedException {
        CountingSink sink = new CountingSink();
        sink.holdOffers();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        assertEquals(1L, sink.entered().poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        // The writer is held inside the sink, so the close is stuck joining it. Interrupting the
        // closing thread must end the wait and say so, not pretend the archive is finished.
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread closer = new Thread(() -> {
            try {
                archive.close();
            } catch (RuntimeException failure) {
                thrown.set(failure);
            } finally {
                done.countDown();
            }
        }, "closer");
        closer.start();
        assertTrue(parks(closer), "the close waits for the writer");
        closer.interrupt();

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(thrown.get() instanceof SiteArchiveException);
        assertTrue(thrown.get().getMessage().contains("interrupted"));
        assertEquals(1, archive.pendingCount(), "the publication is still there to be written");
        assertEquals(0, sink.closeCalls(), "nothing was flushed over an unfinished drain");

        // Letting the sink go lets the writer finish, and a second close completes the job.
        sink.letOffersThrough(8);
        archive.close();
        assertEquals(List.of(1L), sink.accepted());
        assertEquals(0, archive.pendingCount());
        assertEquals(1, sink.closeCalls());
    }

    @Test
    void givesEveryReservationBackSoTheQueueNeverFillsWithGhosts() {
        CountingSink sink = new CountingSink();
        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 2)) {
            // A tick that takes its place and is then refused must leave no trace. Were a single
            // reservation to leak, the third round would block for ever on a queue of two.
            for (int round = 0; round < 200; round++) {
                archive.reserve();
                archive.releaseReservation();
            }
            assertEquals(0, archive.pendingCount());
            archive.reserve();
            archive.publish(snapshot(1L));
            archive.drain();
            assertEquals(List.of(1L), sink.accepted());
        }
    }

    // Helpers

    private static SiteArchiveFailure awaitFailure(SiteDurableArchive archive)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            Optional<SiteArchiveFailure> failure = archive.failure();
            if (failure.isPresent()) return failure.orElseThrow();
            TimeUnit.MILLISECONDS.sleep(1L);
        }
        throw new AssertionError("the writer never reported its failure");
    }

    private static boolean parks(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return true;
            TimeUnit.MILLISECONDS.sleep(1L);
        }
        return false;
    }

    private static DatacenterSiteSnapshot snapshot(long tick) {
        return DatacenterSiteSnapshot.of(SITE, SiteAggregateFixtures.minuteTick(tick),
                SiteAggregateFixtures.site(ROOM_01, SiteAggregateFixtures.room()
                        .tick(tick, 60.0 * tick)
                        .itPower(50.0, 1_000.0, 100.0)
                        .itEnergy(tick)
                        .servers(4, 4, 30.0, 0.5)
                        .build()));
    }

    /** Counts what it was offered and what it accepted, and fails exactly when told to. */
    private static final class CountingSink implements SiteArchiveSink {

        private final List<Long> offered = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<Long> accepted = java.util.Collections.synchronizedList(new ArrayList<>());
        private final BlockingQueue<Long> entered = new LinkedBlockingQueue<>();
        private final Semaphore gate = new Semaphore(Integer.MAX_VALUE / 2);
        private final AtomicInteger closeCalls = new AtomicInteger();
        private final java.util.Set<Long> failFirstOfferOf =
                java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        private volatile boolean failClose;
        private volatile boolean alwaysFail;

        /** The first offer of each of these ticks fails; a second offer of the same tick works. */
        private void failFirstOfferOf(long... ticks) {
            for (long tick : ticks) failFirstOfferOf.add(tick);
        }

        private void alwaysFailOffers() {
            alwaysFail = true;
        }

        private void failNextClose() {
            failClose = true;
        }

        private void holdOffers() {
            gate.drainPermits();
        }

        private void letOffersThrough(int offers) {
            gate.release(offers);
        }

        private BlockingQueue<Long> entered() {
            return entered;
        }

        private List<Long> offered() {
            return List.copyOf(offered);
        }

        private List<Long> accepted() {
            return List.copyOf(accepted);
        }

        private int closeCalls() {
            return closeCalls.get();
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
            long tick = snapshot.tick().index();
            entered.add(tick);
            try {
                gate.acquire();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SiteArchiveException("interrupted in the sink", interrupted);
            }
            offered.add(tick);
            if (alwaysFail || failFirstOfferOf.remove(tick))
                throw new SiteArchiveException("the disk said no at tick " + tick);
            accepted.add(tick);
            return new SiteArchiveWriteResult(
                    List.of(new SiteArchivePublication(ROOM_01, tick - 1L,
                            java.nio.file.Path.of("/tmp/unit-" + (tick - 1L)), tick, tick, 1, true,
                            10L, 100L, false, true)),
                    List.of(tick - 1L), List.of(), tick);
        }

        @Override
        public SiteArchiveWriteResult closeAndFlush() {
            closeCalls.incrementAndGet();
            if (failClose) {
                failClose = false;
                throw new SiteArchiveException("the disk said no while closing");
            }
            return SiteArchiveWriteResult.nothing();
        }
    }
}

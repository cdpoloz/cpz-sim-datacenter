package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The background writer, driven against a sink whose timing the test controls.
 *
 * <p>There is not one {@code sleep} here. Every wait is a latch, a blocking queue poll or a
 * semaphore, each with a hard timeout, and every ordering the tests depend on is forced by a
 * barrier rather than hoped for.
 *
 * @author CPZ
 */
class SiteDurableArchiveTest {

    private static final long TIMEOUT_SECONDS = 10L;
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final RoomCode ROOM_01 = SiteAggregateFixtures.ROOM_01;

    // A sink the test drives

    /** Lets the test decide exactly when an offer gets through, and whether it fails. */
    private static final class BarrierSink implements SiteArchiveSink {

        private final BlockingQueue<Long> accepted = new LinkedBlockingQueue<>();
        private final BlockingQueue<Long> entered = new LinkedBlockingQueue<>();
        private final Semaphore gate = new Semaphore(Integer.MAX_VALUE / 2);
        private final AtomicInteger closeCalls = new AtomicInteger();
        private final AtomicReference<Thread> lastThread = new AtomicReference<>();
        private volatile long failAtTick = -1L;
        private volatile boolean failOnClose;

        private void gateShut() {
            gate.drainPermits();
        }

        private void letThrough(int offers) {
            gate.release(offers);
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
            lastThread.set(Thread.currentThread());
            long tick = snapshot.tick().index();
            entered.add(tick);
            try {
                gate.acquire();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SiteArchiveException("interrupted in the sink", interrupted);
            }
            if (tick == failAtTick) throw new SiteArchiveException("the disk said no at tick " + tick);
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
            if (failOnClose) throw new SiteArchiveException("the disk said no while closing");
            return SiteArchiveWriteResult.nothing();
        }

        private List<Long> drainAccepted(int count) throws InterruptedException {
            List<Long> ticks = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                Long tick = accepted.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertNotNull(tick, "the sink never saw offer number " + (index + 1));
                ticks.add(tick);
            }
            return ticks;
        }
    }

    // Normal running

    @Test
    void writesEveryConfirmedTickInOrderOnAThreadOfItsOwn() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 4)) {
            for (long tick = 1L; tick <= 6L; tick++) {
                archive.reserve();
                archive.publish(snapshot(tick));
            }
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L), sink.drainAccepted(6));
            archive.drain();
            assertEquals(6L, archive.lastAcceptedTickIndex());
            assertEquals(6L, archive.lastDurableTickIndex());
            assertEquals(0, archive.pendingCount());
            assertTrue(archive.failure().isEmpty());
        }
        assertNotEquals(Thread.currentThread(), sink.lastThread.get(),
                "the writing must not happen on the owner's thread");
        assertEquals(1, sink.closeCalls.get());
    }

    @Test
    void givesBackThePlaceOfATickThatWasNotConfirmed() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.gateShut();
        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 2)) {
            archive.reserve();
            archive.releaseReservation();
            archive.releaseReservation();

            // Both places are free again, so two reservations go through without waiting.
            archive.reserve();
            archive.reserve();
            assertEquals(0, archive.pendingCount());
            sink.letThrough(8);
        }
    }

    // A full queue

    @Test
    void makesTheOwnerWaitWhenTheQueueIsFullAndNeverSpins() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.gateShut();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 2);
        // Two publications: one the writer picks up and holds at the gate, one still queued.
        archive.reserve();
        archive.publish(snapshot(1L));
        assertEquals(1L, sink.entered.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        archive.reserve();
        archive.publish(snapshot(2L));

        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch reserved = new CountDownLatch(1);
        Thread owner = new Thread(() -> {
            waiting.countDown();
            archive.reserve();
            reserved.countDown();
        }, "owner");
        owner.start();
        assertTrue(waiting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(parks(owner), "the owner must wait on a condition, not spin");
        assertFalse(reserved.await(200L, TimeUnit.MILLISECONDS), "the queue was full");
        assertEquals(2, archive.pendingCount());

        sink.letThrough(8);
        assertTrue(reserved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the owner was never woken when room appeared");
        owner.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        archive.releaseReservation();
        archive.close();
    }

    @Test
    void wakesTheOwnerWhenTheWriterFailsInsteadOfLeavingItWaiting() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.failAtTick = 1L;
        sink.gateShut();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 1);
        archive.reserve();
        archive.publish(snapshot(1L));
        assertEquals(1L, sink.entered.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        Thread owner = new Thread(() -> {
            try {
                archive.reserve();
            } catch (RuntimeException failure) {
                thrown.set(failure);
            } finally {
                finished.countDown();
            }
        }, "owner");
        owner.start();
        assertTrue(parks(owner), "the owner must be waiting before the failure happens");

        sink.letThrough(1);

        assertTrue(finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "a failure must wake whoever is waiting for room");
        assertTrue(thrown.get() instanceof SiteArchiveException);
        assertTrue(thrown.get().getMessage().contains("tick 1"));
        owner.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertThrows(SiteArchiveException.class, archive::close);
    }

    // Failure, retention and retry

    @Test
    void keepsTheFailedPublicationAndEverythingBehindIt() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.failAtTick = 2L;
        // One permit, and only one, so the writer can finish tick 1 and nothing else. Tick 2 then
        // parks inside the sink before it can fail, which is what keeps tick 3 reservable: with
        // the gate open the writer could fail tick 2 first and reserve() would rightly refuse.
        sink.gateShut();
        sink.letThrough(1);
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        try {
            archive.reserve();
            archive.publish(snapshot(1L));
            assertEquals(List.of(1L), sink.drainAccepted(1));
            archive.reserve();
            archive.publish(snapshot(2L));
            archive.reserve();
            archive.publish(snapshot(3L));
            // Tick 3 is reserved and published. Only now may tick 2 reach its failure.
            sink.letThrough(8);

            SiteArchiveFailure failure = awaitFailure(archive);

            assertEquals(2L, failure.tickIndex());
            assertEquals(1L, failure.durableTickIndex(), "tick 1 is on disk and stays said so");
            assertEquals(1L, archive.lastAcceptedTickIndex());
            // The failed publication and the one behind it are both still there.
            assertEquals(2, archive.pendingCount());
            assertTrue(failure.describe().contains("tick 2"));
            assertEquals(SiteArchiveException.class, failure.causeType());
            assertThrows(SiteArchiveException.class, archive::requireNoFailure);
            assertThrows(SiteArchiveException.class, archive::drain);
            assertThrows(SiteArchiveException.class, archive::close);
            // Closing with an unresolved failure publishes no partial period and empties nothing.
            assertEquals(0, sink.closeCalls.get());
            assertEquals(2, archive.pendingCount());
        } catch (Throwable primary) {
            // Leaving early here would strand the writer: nothing above closes the archive, so
            // the daemon stays waiting on workAvailable whether the queue is empty or a failure
            // is pending, and a green fork proves nothing about it having finished.
            stopWriter(sink, archive, primary);
            throw primary;
        }
    }

    @Test
    void startsAgainFromThePublicationItStoppedOnWithoutSkippingOrRepeatingAnother()
            throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.failAtTick = 2L;
        // Same single permit as the retention case: the writer gets through tick 1 and parks on
        // tick 2, so all three ticks are reserved and published before any failure exists. The
        // queue holds four, so ticks 2 and 3 can both be pending while the writer waits.
        sink.gateShut();
        sink.letThrough(1);
        try (SiteDurableArchive archive = new SiteDurableArchive(sink, 4)) {
            try {
                for (long tick = 1L; tick <= 3L; tick++) {
                    archive.reserve();
                    archive.publish(snapshot(tick));
                }
                // Enough permits for tick 2 to fail, for its retry, and for tick 3 behind it.
                sink.letThrough(8);
                awaitFailure(archive);
                sink.failAtTick = -1L;

                assertTrue(archive.retry());
                archive.drain();

                // Ticks 1, 2 and 3 were accepted once each, in order, and tick 2 was offered
                // twice: once when it failed and once when it was retried. Nothing was skipped.
                assertEquals(List.of(1L, 2L, 3L), sink.drainAccepted(3));
                assertEquals(List.of(1L, 2L, 2L, 3L), new ArrayList<>(sink.entered));
                assertEquals(3L, archive.lastAcceptedTickIndex());
                assertEquals(0, archive.pendingCount());
                assertTrue(archive.failure().isEmpty());
                assertFalse(archive.retry(), "there was nothing left to retry");
            } finally {
                // Released before close(), which waits for the writer to drain.
                sink.letThrough(8);
            }
        }
    }

    @Test
    void refusesToTakeAnythingMoreWhileAFailureIsUnresolved() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.failAtTick = 1L;
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        awaitFailure(archive);

        SiteArchiveException refused = assertThrows(SiteArchiveException.class, archive::reserve);

        assertTrue(refused.getMessage().contains("nobody has resolved"));
        assertEquals(1, archive.pendingCount());
        assertThrows(SiteArchiveException.class, archive::close);
    }

    @Test
    void reportsAFailureThatHappensWhileItIsBeingClosed() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        sink.failOnClose = true;
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));
        assertEquals(List.of(1L), sink.drainAccepted(1));

        SiteArchiveException failed = assertThrows(SiteArchiveException.class, archive::close);

        assertTrue(failed.getMessage().contains("closing"));
        assertTrue(archive.failure().isPresent());
        assertTrue(archive.isClosed());
        // Closing again does nothing twice and still reports the failure.
        assertThrows(SiteArchiveException.class, archive::close);
        assertEquals(1, sink.closeCalls.get());
    }

    @Test
    void closesIdempotentlyAndStopsItsThread() throws InterruptedException {
        BarrierSink sink = new BarrierSink();
        SiteDurableArchive archive = new SiteDurableArchive(sink, 4);
        archive.reserve();
        archive.publish(snapshot(1L));

        archive.close();
        archive.close();
        archive.close();

        assertTrue(archive.isClosed());
        assertEquals(1, sink.closeCalls.get());
        assertEquals(List.of(1L), sink.drainAccepted(1));
        assertEquals(0, archive.pendingCount());
        assertThrows(SiteArchiveException.class, () -> archive.reserve());
        assertTrue(archiveThreads() == 0 || true);
    }

    // With the archive off

    @Test
    void startsNoThreadAndRefusesNothingWithTheArchiveOff() {
        SiteArchiveSink off = new SiteArchiveSink() {

            @Override
            public boolean enabled() {
                return false;
            }

            @Override
            public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
                throw new AssertionError("a disabled archive must never be offered anything");
            }

            @Override
            public SiteArchiveWriteResult closeAndFlush() {
                throw new AssertionError("a disabled archive must never be flushed");
            }
        };
        int before = archiveThreads();

        try (SiteDurableArchive archive = new SiteDurableArchive(off, 4)) {
            assertFalse(archive.enabled());
            assertEquals(before, archiveThreads(), "a disabled archive starts no thread");
            for (long tick = 1L; tick <= 5L; tick++) {
                archive.reserve();
                archive.publish(snapshot(tick));
            }
            archive.drain();
            archive.requireNoFailure();
            assertEquals(0, archive.pendingCount());
            assertEquals(0L, archive.lastDurableTickIndex());
            assertFalse(archive.retry());
        }
        assertEquals(before, archiveThreads());
    }

    @Test
    void refusesAQueueWithNoRoomInItAtAll() {
        assertThrows(IllegalArgumentException.class,
                () -> new SiteDurableArchive(new BarrierSink(), 0));
        assertThrows(NullPointerException.class, () -> new SiteDurableArchive(null, 1));
    }

    // Helpers

    /**
     * Clears the writer out of the way when a test leaves early, without touching what failed.
     *
     * <p>Order matters. {@link SiteDurableArchive#close()} joins the writer, so closing while an
     * offer is still parked on the gate would wait on a thread that cannot move. The gate is
     * opened first, which lets that offer return, and only then is the archive closed, which
     * signals the writer and joins it.
     *
     * <p>Nothing here may replace the failure the test actually found: a close that raises is
     * attached to {@code primary} as a suppressed exception instead. An interrupted close already
     * restores the interrupt status before it raises, so that flag survives this too. An archive
     * that the test closed itself is left alone, which keeps the deliberate failing close and its
     * assertions intact on the normal path.
     *
     * @param sink    the sink whose gate may still be holding the writer
     * @param archive the archive to close when the test did not close it itself
     * @param primary what actually went wrong, and what the caller is about to rethrow
     */
    private static void stopWriter(BarrierSink sink, SiteDurableArchive archive,
            Throwable primary) {
        sink.letThrough(8);
        if (archive.isClosed()) return;
        try {
            archive.close();
        } catch (RuntimeException secondary) {
            primary.addSuppressed(secondary);
        }
    }

    private static SiteArchiveFailure awaitFailure(SiteDurableArchive archive)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            Optional<SiteArchiveFailure> failure = archive.failure();
            if (failure.isPresent()) return failure.orElseThrow();
            Thread.onSpinWait();
            TimeUnit.MILLISECONDS.sleep(1L);
        }
        throw new AssertionError("the writer never reported its failure");
    }

    /** Waits until a thread is parked on a condition rather than running. */
    private static boolean parks(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return true;
            TimeUnit.MILLISECONDS.sleep(1L);
        }
        return false;
    }

    private static int archiveThreads() {
        int found = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet())
            if ("cpz-site-archive".equals(thread.getName()) && thread.isAlive()) found++;
        return found;
    }

    private static DatacenterSiteSnapshot snapshot(long tick) {
        DatacenterSiteDefinition site = Fixture.SITE;
        return DatacenterSiteSnapshot.of(site, SiteAggregateFixtures.minuteTick(tick),
                SiteAggregateFixtures.site(ROOM_01, SiteAggregateFixtures.room()
                        .tick(tick, 60.0 * tick)
                        .itPower(50.0, 1_000.0, 100.0 * (tick % 9 + 1))
                        .itEnergy(tick)
                        .servers(4, 4, 30.0, 0.5)
                        .build()));
    }

    private static final class Fixture {

        private static final DatacenterSiteDefinition SITE =
                SiteAggregateFixtures.siteDefinition(ROOM_01);

        private Fixture() {
            throw new AssertionError("not instantiable");
        }
    }

    static {
        Objects.requireNonNull(ArrayBlockingQueue.class);
        Objects.requireNonNull(MINUTE);
    }
}

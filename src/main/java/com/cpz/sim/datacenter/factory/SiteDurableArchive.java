package com.cpz.sim.datacenter.factory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The durable half of a site's history: one background thread, one bounded queue, one sink.
 *
 * <p>Published in memory and persisted on disk are two different things, and this class is where
 * they are kept apart. The owner confirms a tick and hands it over; the writer thread takes it
 * from the queue and makes it durable some time later. {@link #lastAcceptedTickIndex()} says how
 * far the writer has got, {@link #lastDurableTickIndex()} how far the <b>disk</b> has, and the two
 * are never the same number while a period is still open.
 *
 * <h2>Reserve, then confirm, then hand over</h2>
 * <p>The owner calls {@link #reserve()} <b>before</b> it confirms the tick. That is the only call
 * that can block or fail: it waits while the queue is full and it raises if the writer has already
 * failed. Once it returns, a slot belongs to this tick and {@link #publish} cannot fail, so there
 * is no instant at which a confirmed tick has nowhere to go. A tick that is not confirmed after
 * all releases its slot with {@link #releaseReservation()} and never reaches the queue.
 *
 * <p>So the race the order rules out is both ways round: a rejected tick cannot be queued, because
 * nothing is queued until after the confirmation, and an accepted tick cannot be lost, because its
 * place was taken before it was accepted.
 *
 * <h2>Waiting without spinning, and waking up</h2>
 * <p>A full queue makes the owner wait on a condition, not spin. It is woken by the writer taking
 * an item, by the writer failing, by a close, or by an interrupt - never by a timeout it polls.
 * The writer is never made to wait for the owner.
 *
 * <h2>What a failure leaves</h2>
 * <p>The writer stops at the first failure and <b>keeps</b> the publication it was writing, at the
 * head of the queue, with everything behind it. Nothing is dropped, nothing is skipped and nothing
 * is written twice afterwards: {@link #retry()} starts again from that same publication, and the
 * sink is idempotent for a unit it has already written. A retry is effective whether or not the
 * writer is still there: once it has stopped, the retry finishes the work on the calling thread,
 * because there is nobody else left to do it and answering "yes" while abandoning a confirmed tick
 * would be the worst of both. The owner sees the failure at its next
 * barrier - the next advance, a close or a restart - and never through a callback: nothing here
 * ever calls into the engine.
 *
 * <h2>Capacity and cost</h2>
 * <p>What this component can hold in memory at once, in publications:
 * <pre>
 *     queue capacity + 1 in flight + rooms x ceil(period / step) in the open blocks
 * </pre>
 * <p>The first two are bounded by {@link #queueCapacity()}. The third belongs to the sink and is
 * bounded by the configuration rather than by the length of the run: a period of one simulated
 * hour at one minute per tick holds 60 publications per room, whatever the RAM window keeps and
 * whatever the archive has already written. The writer never asks a window for a tick again - it
 * holds its own references - so a publication the rest of the system has forgotten is still here
 * until it is on disk.
 *
 * <h2>What it does not promise</h2>
 * <p>Nothing in the queue survives the process. A publication that is queued and not yet written
 * is gone if the JVM stops, and no part of this class suggests otherwise; what it does promise is
 * that whatever <b>is</b> on disk is a whole unit, and that the owner can always find out how far
 * that goes.
 */
final class SiteDurableArchive implements AutoCloseable {

    /** How many confirmed publications may wait to be written before the owner is made to wait. */
    static final int DEFAULT_QUEUE_CAPACITY = 8;

    /** How many of the most recent warnings are kept for the owner to read. */
    static final int WARNING_WINDOW = 64;

    private final SiteArchiveSink sink;
    private final int queueCapacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition roomAvailable = lock.newCondition();
    private final Condition workAvailable = lock.newCondition();
    private final Deque<Pending> queue = new ArrayDeque<>();
    private final Deque<SiteArchiveWarning> warnings = new ArrayDeque<>();
    private final Thread writer;

    private int reserved;
    private boolean writing;
    private SiteArchiveFailure failure;
    private long lastAcceptedTickIndex;
    private long lastDurableTickIndex;
    private boolean draining;
    private boolean closed;
    private boolean sinkFlushed;
    private long droppedWarnings;

    /**
     * Opens the durable archive of one run.
     *
     * @param sink          where publications are written
     * @param queueCapacity how many confirmed publications may wait, {@code >= 1}
     */
    SiteDurableArchive(SiteArchiveSink sink, int queueCapacity) {
        this.sink = Objects.requireNonNull(sink, "sink cannot be null");
        if (queueCapacity < 1)
            throw new IllegalArgumentException("queueCapacity must be >= 1: " + queueCapacity);
        this.queueCapacity = queueCapacity;
        if (!sink.enabled()) {
            // With the archive off there is no thread, no queue and no file. Nothing to start.
            this.writer = null;
            return;
        }
        this.writer = new Thread(this::drainForever, "cpz-site-archive");
        this.writer.setDaemon(true);
        this.writer.start();
    }

    /**
     * @return whether anything is written at all
     */
    boolean enabled() {
        return sink.enabled();
    }

    /**
     * @return how many confirmed publications may wait to be written
     */
    int queueCapacity() {
        return queueCapacity;
    }

    // The owner's side

    /**
     * Takes a place in the queue for a tick that is about to be confirmed.
     *
     * <p>Waits while the queue is full. Returns as soon as a place is free, and raises instead if
     * the writer has already failed, if the archive is closed, or if the calling thread is
     * interrupted while it waits.
     *
     * @throws SiteArchiveException if the writer has failed, if the archive is closed, or if the
     *                              wait was interrupted
     */
    void reserve() {
        if (!enabled()) return;
        lock.lock();
        try {
            while (true) {
                if (failure != null)
                    throw new SiteArchiveException("the site archive has a failure that nobody has"
                            + " resolved, so no further tick may be confirmed: "
                            + failure.describe(), failure.durablePath(), null);
                if (closed)
                    throw new SiteArchiveException("the site archive is closed and takes no more"
                            + " publications");
                // The publication being written is still at the head of the queue, so
                // queue.size() already counts the work in flight. Adding `writing` here would
                // count it twice and make a queue of two look full with one item in it.
                if (queue.size() + reserved < queueCapacity) {
                    reserved++;
                    return;
                }
                roomAvailable.await();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SiteArchiveException("the wait for room in the site archive was interrupted",
                    interrupted);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Hands a confirmed publication over, into the place {@link #reserve()} took. Cannot fail.
     *
     * @param snapshot the publication of the tick that was just confirmed
     */
    void publish(DatacenterSiteSnapshot snapshot) {
        if (!enabled()) return;
        Objects.requireNonNull(snapshot, "snapshot cannot be null");
        lock.lock();
        try {
            if (reserved > 0) reserved--;
            queue.addLast(new Pending(snapshot));
            workAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gives back a place taken for a tick that was not confirmed after all.
     */
    void releaseReservation() {
        if (!enabled()) return;
        lock.lock();
        try {
            if (reserved > 0) {
                reserved--;
                roomAvailable.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return the failure the writer stopped at, empty while there is none
     */
    Optional<SiteArchiveFailure> failure() {
        lock.lock();
        try {
            return Optional.ofNullable(failure);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The barrier the owner crosses before advancing, closing or restarting.
     *
     * @throws SiteArchiveException if the writer has failed and nobody has resolved it
     */
    void requireNoFailure() {
        Optional<SiteArchiveFailure> pending = failure();
        if (pending.isEmpty()) return;
        throw new SiteArchiveException(pending.orElseThrow().describe(),
                pending.orElseThrow().durablePath(), null);
    }

    /**
     * Clears the failure and lets the writer start again from the publication it stopped on.
     *
     * <p>Nothing is dropped and nothing is skipped: the queue is exactly as the failure left it,
     * and the sink refuses to write a unit twice, so a retry that succeeds leaves the archive as
     * if the failure had never happened.
     *
     * <p>It covers the failure of a close as much as the failure of a write. After a close that
     * could not finish there is nothing queued, no open period and no thread, and the only thing
     * missing is a directory entry: the retry asks the sink for it again on the calling thread,
     * and either the obligation is gone or the same diagnosis is put back for the owner to see.
     *
     * @return whether there was a failure to retry
     */
    boolean retry() {
        if (!enabled()) return false;
        lock.lock();
        try {
            if (failure == null) return false;
            failure = null;
            workAvailable.signalAll();
            roomAvailable.signalAll();
        } finally {
            lock.unlock();
        }
        // Clearing the failure is enough while the writer is alive: it is parked on that very
        // condition and picks the work up again. Once it has stopped - a close joined it, or an
        // interrupt ended it - there is nobody left to signal, and a retry that only cleared a
        // flag would answer "yes" while quietly abandoning everything still queued. So the
        // calling thread finishes the work itself. It is safe precisely because the writer is
        // gone: nothing else is touching the queue or the sink.
        if (!writerRunning()) drainHere(isClosed());
        return true;
    }

    /**
     * @return whether the background writer thread is still running
     */
    boolean writerRunning() {
        return writer != null && writer.isAlive();
    }

    /**
     * @return the newest tick the writer has taken from the queue without failing; it may still
     *         be in an open period and not on disk
     */
    long lastAcceptedTickIndex() {
        lock.lock();
        try {
            return lastAcceptedTickIndex;
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return the newest tick that is certainly on disk for every room of the site, 0 when none is
     */
    long lastDurableTickIndex() {
        lock.lock();
        try {
            return lastDurableTickIndex;
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return how many confirmed publications are waiting or being written
     */
    /**
     * What the writer noticed and did not stop for, newest last.
     *
     * <p>Bounded at {@value #WARNING_WINDOW} so a run that warns on every tick cannot grow a list
     * for ever. When it overflows the oldest go first and {@link #droppedWarningCount()} counts
     * them, because losing the count as well would turn a bounded window into a silent one.
     *
     * @return the warnings still held, oldest first
     */
    List<SiteArchiveWarning> warnings() {
        lock.lock();
        try {
            return List.copyOf(warnings);
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return how many warnings were dropped to keep the window bounded
     */
    long droppedWarningCount() {
        lock.lock();
        try {
            return droppedWarnings;
        } finally {
            lock.unlock();
        }
    }

    int pendingCount() {
        lock.lock();
        try {
            // The one being written has not left the queue, so this counts it once.
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until everything confirmed so far is written, without closing the archive.
     *
     * @throws SiteArchiveException if the writer failed while draining, or the wait was
     *                              interrupted. The queue is left as the failure found it.
     */
    void drain() {
        if (!enabled()) return;
        lock.lock();
        try {
            while (failure == null && !queue.isEmpty()) ownerWait();
        } finally {
            lock.unlock();
        }
        requireNoFailure();
    }

    /**
     * Closes the archive for good: drains what is queued, publishes the partial period, stops the
     * thread and lets go of everything. Doing it twice does nothing twice.
     *
     * @throws SiteArchiveException if something could not be made durable. Even then the thread is
     *                              stopped and the queue is left intact for a person to look at.
     */
    @Override
    public void close() {
        if (!enabled()) {
            closed = true;
            return;
        }
        lock.lock();
        try {
            closed = true;
            draining = true;
            workAvailable.signalAll();
            roomAvailable.signalAll();
        } finally {
            lock.unlock();
        }
        // Every call waits for the writer, not only the first. A close that was interrupted left
        // the writer running, and a second close that skipped the wait would start writing the
        // very publication the writer still has in its hands. Joining a thread that has already
        // finished costs nothing.
        try {
            writer.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SiteArchiveException("the wait for the site archive writer to finish was"
                    + " interrupted", interrupted);
        }
        // The writer is gone by now. Whatever is still queued with no unresolved failure is
        // finished here rather than abandoned, which is what makes a retry between two closes
        // durable instead of merely silent. With a failure still open this writes nothing and
        // flushes nothing: the pending work and the diagnosis are both kept. It ends by asking
        // the sink once more for whatever name the device was owed.
        drainHere(true);
        // A close that leaves an obligation is not a close that finished. Everything is kept -
        // the diagnosis, the obligation inside the sink and anything still queued - and the owner
        // can retry as often as it needs to and close again.
        requireNoFailure();
    }

    /**
     * @return whether the archive has been closed
     */
    boolean isClosed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Finishes the queued work on the calling thread, which is only ever done once the background
     * writer has stopped.
     *
     * <p>It stops at the first failure and leaves that publication at the head of the queue, like
     * the writer does, so what is kept and what is reported do not depend on which thread was
     * doing the writing.
     *
     * @param alsoFlush whether to publish the open period afterwards, which a close wants and a
     *                  retry on a still-open archive does not
     */
    private void drainHere(boolean alsoFlush) {
        // Two threads must never be writing the same publication. Every caller gets here with the
        // writer provably stopped - joined by a close, or ended by an interrupt - and this refuses
        // to proceed if that ever stops being true.
        if (writerRunning())
            throw new IllegalStateException("the site archive writer is still running and the"
                    + " calling thread must not write alongside it");
        while (true) {
            Pending next;
            lock.lock();
            try {
                if (failure != null || queue.isEmpty()) break;
                next = queue.peekFirst();
                writing = true;
            } finally {
                lock.unlock();
            }
            write(next);
        }
        boolean flush;
        lock.lock();
        try {
            flush = alsoFlush && !sinkFlushed && failure == null;
        } finally {
            lock.unlock();
        }
        if (flush) flushAndStop();
        // The open period is down and a name may still be owed. Settling it writes nothing, so it
        // is safe here and it is the only moment left at which it can be settled at all.
        settleDurabilityDebt();
    }

    /**
     * Asks the sink again for the names the device was owed, and says so if it is still owed them.
     *
     * <p>Once the open period has been published, every tick this archive accepted should be
     * inside the durable prefix. While it is not, the run has an <b>obligation</b>: the bytes are
     * on the device and some directory entry is not, and nobody can say the run would survive a
     * crash. That is not something a close may pass over in silence, and it is not something the
     * warning window can be asked about - a window forgets, and an obligation does not.
     *
     * <p>So the question is put to the sink, which is what holds the obligations: it is asked to
     * try again, it writes nothing, and what it answers decides. Settled means the close can
     * finish. Still owed means a failure, with the same shape as any other, which the owner sees
     * at its next barrier and can retry as often as it likes.
     */
    private void settleDurabilityDebt() {
        lock.lock();
        try {
            if (failure != null || !owesDurability()) return;
        } finally {
            lock.unlock();
        }
        SiteArchiveWriteResult result = null;
        RuntimeException broken = null;
        try {
            result = sink.retryDurability();
        } catch (RuntimeException failed) {
            broken = failed;
        }
        lock.lock();
        try {
            if (broken == null) recordDurable(result);
            if (!owesDurability()) {
                roomAvailable.signalAll();
                return;
            }
            RuntimeException cause = broken != null ? broken : new SiteArchiveException(
                    "the archive published every tick up to " + lastAcceptedTickIndex + " and the"
                            + " device has not confirmed the names past tick "
                            + lastDurableTickIndex + ", so this run cannot be closed as durable",
                    Optional.empty(), null);
            failure = SiteArchiveFailure.of(lastAcceptedTickIndex, lastDurableTickIndex,
                    queue.size(), cause);
            roomAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return whether the open period is down and the durable prefix still falls short of what
     *         this archive accepted; the lock must be held
     */
    private boolean owesDurability() {
        return sinkFlushed && lastAcceptedTickIndex > 0L
                && lastDurableTickIndex < lastAcceptedTickIndex;
    }

    /**
     * @return whether the device is still owed a name for a tick this archive accepted
     */
    boolean durabilityOwed() {
        lock.lock();
        try {
            return owesDurability();
        } finally {
            lock.unlock();
        }
    }

    // The writer's side

    private void drainForever() {
        while (true) {
            Pending next;
            lock.lock();
            try {
                while (queue.isEmpty() && failure == null && !draining)
                    if (!writerWait()) return;
                if (failure != null) {
                    // Stopped at a failure. The queue keeps the publication the writer could not
                    // write and everything behind it, in order, until somebody retries or closes.
                    if (draining) break;
                    while (failure != null && !draining)
                        if (!writerWait()) return;
                    continue;
                }
                if (queue.isEmpty()) break;
                next = queue.peekFirst();
                writing = true;
            } finally {
                lock.unlock();
            }
            write(next);
        }
        flushAndStop();
    }

    private void write(Pending pending) {
        SiteArchiveWriteResult result = null;
        RuntimeException broken = null;
        try {
            result = sink.offer(pending.snapshot());
        } catch (RuntimeException failed) {
            broken = failed;
        }
        lock.lock();
        try {
            writing = false;
            if (broken != null) {
                // The publication stays where it is, at the head of the queue.
                failure = SiteArchiveFailure.of(pending.snapshot().tick().index(),
                        lastDurableTickIndex, queue.size(), broken);
            } else {
                queue.pollFirst();
                lastAcceptedTickIndex = pending.snapshot().tick().index();
                recordDurable(result);
            }
            roomAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Publishes the partial period and stops. A failure that is still unresolved means the open
     * period is <b>not</b> flushed: nothing is emptied before somebody has decided what to do
     * about what could not be written.
     */
    private void flushAndStop() {
        boolean flush;
        lock.lock();
        try {
            flush = failure == null && !sinkFlushed;
        } finally {
            lock.unlock();
        }
        if (!flush) {
            // Nothing was flushed, so nothing may be recorded as flushed. Saying otherwise here
            // was what made a later retry skip the final publication altogether and call an
            // abandoned open period durable.
            lock.lock();
            try {
                roomAvailable.signalAll();
            } finally {
                lock.unlock();
            }
            return;
        }
        SiteArchiveWriteResult result = null;
        RuntimeException broken = null;
        try {
            result = sink.closeAndFlush();
        } catch (RuntimeException failed) {
            broken = failed;
        }
        lock.lock();
        try {
            if (broken != null) {
                failure = SiteArchiveFailure.of(Math.max(lastAcceptedTickIndex, 1L),
                        lastDurableTickIndex, queue.size(), broken);
            } else {
                // The open period is on disk. Saying so is what keeps a later close, or a retry,
                // from asking the sink to flush a second time.
                sinkFlushed = true;
                recordDurable(result);
            }
            roomAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void recordDurable(SiteArchiveWriteResult result) {
        if (result == null) return;
        for (SiteArchiveWarning warning : result.warnings()) {
            warnings.addLast(warning);
            if (warnings.size() > WARNING_WINDOW) {
                warnings.removeFirst();
                droppedWarnings++;
            }
        }
        // The sink is the one that knows what reached the device: which periods are whole, which
        // names are still owed and whether the run configuration itself is down. It states the
        // continuous prefix of ticks that are on the device, and this only has to keep it
        // monotone. Recomputing it here from the publications of a single call could not see an
        // obligation left by an earlier one, and that is precisely how a later period going down
        // cleanly used to carry an earlier one over the line.
        lastDurableTickIndex = Math.max(lastDurableTickIndex, result.durableTickIndex());
    }

    /**
     * The writer's wait. An interrupt is not an error to report into the queue: it is a request to
     * stop, so the thread leaves without flushing and the queue keeps everything.
     *
     * @return {@code false} when the thread was interrupted and must leave
     */
    private boolean writerWait() {
        try {
            workAvailable.await();
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The owner's wait, woken by the writer finishing an item, failing or stopping. */
    private void ownerWait() {
        try {
            roomAvailable.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SiteArchiveException("a wait on the site archive was interrupted",
                    interrupted);
        }
    }

    /** One confirmed publication waiting to be written. */
    private record Pending(DatacenterSiteSnapshot snapshot) {

        private Pending {
            Objects.requireNonNull(snapshot, "snapshot cannot be null");
        }
    }
}

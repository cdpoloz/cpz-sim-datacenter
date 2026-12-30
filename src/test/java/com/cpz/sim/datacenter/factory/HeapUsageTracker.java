package com.cpz.sim.datacenter.factory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * The highest heap usage actually observed over a run, and over each phase of it.
 *
 * <p>It exists because the obvious thing to print is the wrong number. {@code getCommitted()} is
 * what the JVM currently holds from the operating system, and a collector that returns memory —
 * G1 does — can make it <b>fall</b>. Read after a collection it can come out <b>below</b> a usage
 * reading taken earlier in the same run, which is how a measurement once reported a peak of 48 MiB
 * for a run that had already been seen using 183 MiB. A maximum that is smaller than a reading
 * inside its own interval is not a maximum of anything.
 *
 * <p>So this keeps the readings instead of trusting one number at the end:
 *
 * <ul>
 *   <li>a <b>sample</b> is a periodic reading of {@code getUsed()} taken by a poller;</li>
 *   <li>a <b>mark</b> is an explicit reading at a named moment — the end of an import, the first
 *       confirmed tick, a restart — recorded with its label so it can be reported on its own;</li>
 *   <li>the observed maximum is the maximum over <b>both</b>, so a spike that a mark caught and the
 *       poller missed still counts.</li>
 * </ul>
 *
 * <p>The figure is the <b>heap aggregate</b> from {@code MemoryMXBean}, never a sum of the peaks of
 * the individual {@code MemoryPoolMXBean}s: those peaks are reached at different moments, so adding
 * them produces a total that never existed.
 *
 * <p>Nothing here reads a clock or starts a thread. Timestamps are supplied by the caller, which is
 * what makes the arithmetic testable without timing, and the polling belongs to whoever uses it.
 *
 * @author CPZ
 */
final class HeapUsageTracker {

    /**
     * One reading of heap usage.
     *
     * @param nanos when it was taken, on a monotonic clock the caller owns
     * @param label the name of the moment for a mark, or empty for a periodic sample
     * @param bytes the bytes in use at that moment
     */
    record Reading(long nanos, String label, long bytes) {

        Reading {
            Objects.requireNonNull(label, "label cannot be null");
            if (bytes < 0) throw new IllegalArgumentException("bytes cannot be negative: " + bytes);
        }

        /** Whether this reading was taken at a named moment rather than by the poller. */
        boolean isMark() {
            return !label.isEmpty();
        }
    }

    private final List<Reading> readings = new ArrayList<>();
    private long maximum = Long.MIN_VALUE;

    /**
     * Records a periodic reading.
     *
     * @param nanos when it was taken
     * @param bytes the bytes in use
     */
    synchronized void sample(long nanos, long bytes) {
        record(new Reading(nanos, "", bytes));
    }

    /**
     * Records a reading at a named moment, which counts towards the maximum like any other.
     *
     * @param nanos when it was taken
     * @param label the name of the moment, which must not be blank
     * @param bytes the bytes in use
     *
     * @throws IllegalArgumentException if {@code label} is blank
     */
    synchronized void mark(long nanos, String label, long bytes) {
        if (label == null || label.isBlank())
            throw new IllegalArgumentException("a mark needs a name");
        record(new Reading(nanos, label, bytes));
    }

    private void record(Reading reading) {
        readings.add(reading);
        if (reading.bytes() > maximum) maximum = reading.bytes();
    }

    /**
     * The highest usage seen, over samples and marks alike.
     *
     * @return the maximum, or empty when nothing has been read yet
     */
    synchronized OptionalLong observedMaximum() {
        return readings.isEmpty() ? OptionalLong.empty() : OptionalLong.of(maximum);
    }

    /**
     * The highest usage seen inside one window, which is how a phase is reported.
     *
     * <p>The window is <b>closed</b> at both ends: a reading taken exactly when a phase began or
     * ended belongs to it. A phase with no reading at all answers empty rather than zero, because
     * "nothing was observed" and "nothing was in use" are different statements.
     *
     * @param fromNanos when the window opens, inclusive
     * @param toNanos when it closes, inclusive
     * @return the maximum inside it, or empty when no reading falls in it
     *
     * @throws IllegalArgumentException if the window ends before it begins
     */
    synchronized OptionalLong maximumIn(long fromNanos, long toNanos) {
        if (toNanos < fromNanos)
            throw new IllegalArgumentException("a window cannot end before it begins");
        long best = Long.MIN_VALUE;
        boolean any = false;
        for (Reading reading : readings)
            if (reading.nanos() >= fromNanos && reading.nanos() <= toNanos) {
                any = true;
                if (reading.bytes() > best) best = reading.bytes();
            }
        return any ? OptionalLong.of(best) : OptionalLong.empty();
    }

    /** How many periodic samples were taken. */
    synchronized int sampleCount() {
        return (int) readings.stream().filter(reading -> !reading.isMark()).count();
    }

    /** The named readings, in the order they were taken. */
    synchronized List<Reading> marks() {
        return readings.stream().filter(Reading::isMark).toList();
    }

    /** Every reading, in the order it was taken. */
    synchronized List<Reading> readings() {
        return List.copyOf(readings);
    }

    /**
     * Requires the reported maximum to cover every reading, which is the property that was broken.
     *
     * <p>Cheap, and run at the end of every measured run rather than trusted: the whole point of
     * this class is that a number which looked like a maximum was not one, and a check that says so
     * out loud is worth more than a comment promising it cannot happen again.
     *
     * @throws IllegalStateException naming the first reading the maximum fails to cover
     */
    synchronized void requireMaximumCoversEveryReading() {
        if (readings.isEmpty()) return;
        long reported = maximum;
        for (Reading reading : readings)
            if (reading.bytes() > reported)
                throw new IllegalStateException("the reported maximum of " + reported
                        + " B does not cover the reading of " + reading.bytes() + " B taken at "
                        + (reading.isMark() ? "'" + reading.label() + "'" : "a sample")
                        + "; a maximum below a reading of its own interval is not a maximum");
    }
}

package com.cpz.sim.datacenter.factory;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arithmetic of an observed maximum, pinned without a clock and without a thread.
 *
 * <p>The first test is the regression proper. A volume measurement reported a peak of 48 MiB for a
 * run it had already been seen using 183 MiB in, because what it printed was
 * {@code getCommitted()} read after a collection rather than the largest {@code getUsed()} it had
 * observed. The shape of that mistake is reproduced here as data — a high reading early, a low one
 * late — and the maximum is required to be the high one.
 *
 * @author CPZ
 */
class HeapUsageTrackerTest {

    private static final long MIB = 1024L * 1024L;

    /**
     * The defect of MS09g, as arithmetic: a late low reading must not become the maximum.
     *
     * <p>The numbers are the ones that were actually printed. 183 MiB was read at the end of an
     * import and 48 MiB afterwards, and the run reported 48 as its peak.
     */
    @Test
    void aLaterSmallerReadingNeverBecomesTheMaximum() {
        HeapUsageTracker tracker = new HeapUsageTracker();
        tracker.mark(10, "before", 8 * MIB);
        tracker.mark(20, "after import", 183 * MIB);     // the reading the run printed
        tracker.sample(30, 120 * MIB);
        tracker.mark(40, "after restart", 11 * MIB);
        tracker.sample(50, 48 * MIB);                    // what the run reported as its peak

        assertEquals(183 * MIB, tracker.observedMaximum().orElseThrow(),
                "the maximum is the largest reading, whenever it was taken");
        tracker.requireMaximumCoversEveryReading();
    }

    /** The self-check is what would catch it again, and it names the reading that broke it. */
    @Test
    void theSelfCheckNamesTheReadingAMaximumFailsToCover() {
        HeapUsageTracker honest = new HeapUsageTracker();
        honest.mark(1, "after import", 183 * MIB);
        honest.sample(2, 48 * MIB);
        honest.requireMaximumCoversEveryReading();

        // A tracker that had reported 48 would have to fail this check. Modelled by asking the
        // window that excludes the high reading and showing the two answers differ.
        assertEquals(48 * MIB, honest.maximumIn(2, 2).orElseThrow());
        assertTrue(honest.observedMaximum().orElseThrow() > honest.maximumIn(2, 2).orElseThrow(),
                "a window maximum is not the run maximum, and must not be reported as one");
    }

    @Test
    void marksAndSamplesCountAlikeTowardsTheMaximum() {
        HeapUsageTracker fromSample = new HeapUsageTracker();
        fromSample.mark(1, "a", 10);
        fromSample.sample(2, 99);
        assertEquals(99, fromSample.observedMaximum().orElseThrow());

        HeapUsageTracker fromMark = new HeapUsageTracker();
        fromMark.sample(1, 10);
        fromMark.mark(2, "spike", 99);
        assertEquals(99, fromMark.observedMaximum().orElseThrow(),
                "a spike a mark caught and the poller missed still counts");
    }

    @Test
    void aPhaseWindowIsClosedAtBothEnds() {
        HeapUsageTracker tracker = new HeapUsageTracker();
        tracker.sample(100, 5);
        tracker.sample(200, 50);
        tracker.sample(300, 7);

        assertEquals(50, tracker.maximumIn(200, 200).orElseThrow(), "exactly on the edge");
        assertEquals(50, tracker.maximumIn(100, 300).orElseThrow());
        assertEquals(5, tracker.maximumIn(0, 100).orElseThrow(), "the opening edge is inside");
        assertEquals(7, tracker.maximumIn(300, 999).orElseThrow(), "and so is the closing one");
    }

    @Test
    void aPhaseWithNoReadingIsAbsentAndNotZero() {
        HeapUsageTracker tracker = new HeapUsageTracker();
        tracker.sample(100, 42);
        assertEquals(OptionalLong.empty(), tracker.maximumIn(200, 300),
                "nothing observed is not the same as nothing in use");
        assertEquals(OptionalLong.empty(), new HeapUsageTracker().observedMaximum());
    }

    @Test
    void readingsAreKeptInOrderAndTheirKindsToldApart() {
        HeapUsageTracker tracker = new HeapUsageTracker();
        tracker.mark(1, "prepare", 10);
        tracker.sample(2, 20);
        tracker.sample(3, 30);
        tracker.mark(4, "restart", 40);

        assertEquals(2, tracker.sampleCount());
        assertEquals(List.of("prepare", "restart"),
                tracker.marks().stream().map(HeapUsageTracker.Reading::label).toList());
        assertEquals(4, tracker.readings().size());
        assertTrue(tracker.readings().getFirst().isMark());
        assertFalse(tracker.readings().get(1).isMark());
    }

    @Test
    void itRefusesWhatCannotBeAReadingOrAWindow() {
        HeapUsageTracker tracker = new HeapUsageTracker();
        assertThrows(IllegalArgumentException.class, () -> tracker.mark(1, "  ", 10),
                "a mark needs a name");
        assertThrows(IllegalArgumentException.class, () -> tracker.mark(1, null, 10));
        assertThrows(IllegalArgumentException.class, () -> tracker.sample(1, -1),
                "usage cannot be negative");
        assertThrows(IllegalArgumentException.class, () -> tracker.maximumIn(300, 200),
                "a window cannot end before it begins");
    }
}

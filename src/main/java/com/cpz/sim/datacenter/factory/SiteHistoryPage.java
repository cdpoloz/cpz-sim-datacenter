package com.cpz.sim.datacenter.factory;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * One page of an answer, and everything needed to tell four different kinds of nothing apart.
 *
 * <h2>The four kinds of nothing</h2>
 * <table border="1">
 *   <caption>Reading an empty or short answer</caption>
 *   <tr><th>What happened</th><th>How it shows</th></tr>
 *   <tr><td>The subject does not exist: a room the run does not declare, a rack no retained tick
 *       has</td><td>{@link #subjectKnown()} is {@code false}</td></tr>
 *   <tr><td>The ticks are older than the window that answers this level</td>
 *       <td>{@link #outOfRetention()} is {@code true}, and {@link #oldestRetainedTickIndex()} says
 *       how far back the window goes</td></tr>
 *   <tr><td>The ticks are retained, but not at this level: the reduced window still has them and
 *       the full one does not</td><td>the level {@link #detail()} needs full snapshots and
 *       {@link #outOfRetention()} is {@code true}; the reduced levels answer the same ticks</td></tr>
 *   <tr><td>The measurement itself is absent on a tick the answer does carry</td>
 *       <td>{@code NaN} inside the sample, never a missing sample</td></tr>
 * </table>
 *
 * <h2>A detailed answer is never an aggregate in disguise</h2>
 * <p>{@link #detail()} is always the level that was asked for. A question about a rack whose ticks
 * have left the full window comes back with fewer samples, or none, and says so; it never comes
 * back with the room's figures relabelled. The type of {@code T} makes the substitution impossible
 * to write, and the flags make the shortfall impossible to miss.
 *
 * @param <T>                     what each sample carries
 * @param detail                  the level that was asked for and answered
 * @param samples                 the samples, in ascending tick order, at most the page size
 * @param requested               the interval the question covered
 * @param nextTickIndex           where to continue, empty when the interval is exhausted
 * @param subjectKnown            whether the room, aisle, column, rack or server exists at all
 * @param oldestRetainedTickIndex the oldest tick the answering window holds, 0 when it is empty
 * @param newestRetainedTickIndex the newest tick it holds, 0 when it is empty
 */
record SiteHistoryPage<T>(
        SiteHistoryDetail detail,
        List<SiteHistorySample<T>> samples,
        SiteHistoryQuery requested,
        OptionalLong nextTickIndex,
        boolean subjectKnown,
        long oldestRetainedTickIndex,
        long newestRetainedTickIndex
) {

    SiteHistoryPage {
        Objects.requireNonNull(detail, "detail cannot be null");
        Objects.requireNonNull(samples, "samples cannot be null");
        Objects.requireNonNull(requested, "requested cannot be null");
        Objects.requireNonNull(nextTickIndex, "nextTickIndex cannot be null");
        samples = List.copyOf(samples);
        if (samples.size() > requested.maxSamples())
            throw new IllegalArgumentException("a page carries at most " + requested.maxSamples()
                    + " samples: " + samples.size());
        long previous = 0L;
        for (SiteHistorySample<T> sample : samples) {
            if (sample.tickIndex() <= previous)
                throw new IllegalArgumentException("samples come in ascending tick order and never"
                        + " repeat: " + previous + " then " + sample.tickIndex());
            if (sample.tickIndex() < requested.firstTickIndex()
                    || sample.tickIndex() > requested.lastTickIndex())
                throw new IllegalArgumentException("sample at tick " + sample.tickIndex()
                        + " falls outside the interval the question asked for");
            previous = sample.tickIndex();
        }
        if (oldestRetainedTickIndex < 0L || newestRetainedTickIndex < 0L)
            throw new IllegalArgumentException("retained tick indices must be >= 0");
        if ((oldestRetainedTickIndex == 0L) != (newestRetainedTickIndex == 0L))
            throw new IllegalArgumentException("an empty window has no bounds at all: oldest="
                    + oldestRetainedTickIndex + ", newest=" + newestRetainedTickIndex);
        if (oldestRetainedTickIndex > newestRetainedTickIndex)
            throw new IllegalArgumentException("the oldest retained tick cannot be newer than the"
                    + " newest: " + oldestRetainedTickIndex + " > " + newestRetainedTickIndex);
        if (nextTickIndex.isPresent()
                && (nextTickIndex.orElseThrow() <= previous
                || nextTickIndex.orElseThrow() > requested.lastTickIndex()))
            throw new IllegalArgumentException("a continuation points past the samples of this page"
                    + " and no further than the interval: " + nextTickIndex.orElseThrow());
    }

    /**
     * @return whether this page carries no sample at all
     */
    boolean isEmpty() {
        return samples.isEmpty();
    }

    /**
     * @return whether the answering window is holding nothing, which makes every other answer
     *         about retention meaningless
     */
    boolean windowIsEmpty() {
        return newestRetainedTickIndex == 0L;
    }

    /**
     * Whether part of what was asked for had already been dropped by the window that answers this
     * level.
     *
     * @return {@code true} when the interval reaches further back than the window does
     */
    boolean outOfRetention() {
        if (windowIsEmpty()) return true;
        return requested.firstTickIndex() < oldestRetainedTickIndex;
    }

    /**
     * Whether part of what was asked for simply has not happened yet.
     *
     * @return {@code true} when the interval reaches past the newest confirmed tick
     */
    boolean beyondLastRecorded() {
        if (windowIsEmpty()) return true;
        return requested.lastTickIndex() > newestRetainedTickIndex;
    }

    /**
     * @return whether every tick of the interval that the window holds is in this page
     */
    boolean complete() {
        return nextTickIndex.isEmpty() && subjectKnown && !outOfRetention() && !beyondLastRecorded();
    }
}

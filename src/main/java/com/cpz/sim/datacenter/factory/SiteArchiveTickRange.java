package com.cpz.sim.datacenter.factory;

/**
 * A closed, ordered span of ticks.
 *
 * @param firstTickIndex the first tick of the span, {@code >= 1}
 * @param lastTickIndex  the last tick of the span, {@code >= firstTickIndex}
 */
record SiteArchiveTickRange(long firstTickIndex, long lastTickIndex) {

    SiteArchiveTickRange {
        if (firstTickIndex < 1L)
            throw new IllegalArgumentException("a tick range starts at 1 or later: "
                    + firstTickIndex);
        if (lastTickIndex < firstTickIndex)
            throw new IllegalArgumentException("a tick range must be ordered: [" + firstTickIndex
                    + ", " + lastTickIndex + "]");
    }

    /**
     * @return how many ticks the span covers
     */
    long tickCount() {
        return lastTickIndex - firstTickIndex + 1L;
    }

    /**
     * @param tickIndex a tick
     * @return whether it falls inside this span
     */
    boolean holds(long tickIndex) {
        return tickIndex >= firstTickIndex && tickIndex <= lastTickIndex;
    }

    /**
     * @param other another span
     * @return whether the two share at least one tick
     */
    boolean overlaps(SiteArchiveTickRange other) {
        return firstTickIndex <= other.lastTickIndex && other.firstTickIndex <= lastTickIndex;
    }
}

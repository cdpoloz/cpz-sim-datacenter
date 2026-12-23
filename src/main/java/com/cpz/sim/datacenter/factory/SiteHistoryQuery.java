package com.cpz.sim.datacenter.factory;

/**
 * A closed interval of ticks and how many samples to answer with at once.
 *
 * <p>The interval is <b>inclusive at both ends</b> and ordered: {@code [first, last]} with
 * {@code first <= last}. It starts at tick 1 at the earliest, because tick 0 is the origin of a
 * run and no tick was confirmed there.
 *
 * <p>{@code maxSamples} bounds the work of one call, so a question about a year does not have to
 * be answered in one allocation. A page that stops early says where to continue, and
 * {@link #continuingFrom(long)} builds the next query from it.
 *
 * @param firstTickIndex the first tick of interest, {@code >= 1}
 * @param lastTickIndex  the last tick of interest, {@code >= firstTickIndex}
 * @param maxSamples     the most samples one page may carry, {@code >= 1}
 */
record SiteHistoryQuery(long firstTickIndex, long lastTickIndex, int maxSamples) {

    /** What a query asks for when the caller does not say: enough for an hour of minutes. */
    static final int DEFAULT_MAX_SAMPLES = 1_440;

    SiteHistoryQuery {
        if (firstTickIndex < 1L)
            throw new IllegalArgumentException("firstTickIndex must be >= 1, because no tick was"
                    + " confirmed at the origin of the run: " + firstTickIndex);
        if (lastTickIndex < firstTickIndex)
            throw new IllegalArgumentException("the interval must be ordered: firstTickIndex="
                    + firstTickIndex + ", lastTickIndex=" + lastTickIndex);
        if (maxSamples < 1)
            throw new IllegalArgumentException("maxSamples must be >= 1: " + maxSamples);
    }

    /**
     * An interval answered in pages of the default size.
     *
     * @param firstTickIndex the first tick of interest
     * @param lastTickIndex  the last tick of interest
     * @return the query
     */
    static SiteHistoryQuery between(long firstTickIndex, long lastTickIndex) {
        return new SiteHistoryQuery(firstTickIndex, lastTickIndex, DEFAULT_MAX_SAMPLES);
    }

    /**
     * One tick.
     *
     * @param tickIndex the tick of interest
     * @return the query
     */
    static SiteHistoryQuery at(long tickIndex) {
        return new SiteHistoryQuery(tickIndex, tickIndex, 1);
    }

    /**
     * The same question, resumed where a page left off.
     *
     * @param tickIndex the tick the previous page named as its continuation
     * @return a query over the rest of the interval
     * @throws IllegalArgumentException if that tick is not inside this interval
     */
    SiteHistoryQuery continuingFrom(long tickIndex) {
        if (tickIndex < firstTickIndex || tickIndex > lastTickIndex)
            throw new IllegalArgumentException("a continuation stays inside the interval ["
                    + firstTickIndex + ", " + lastTickIndex + "]: " + tickIndex);
        return new SiteHistoryQuery(tickIndex, lastTickIndex, maxSamples);
    }

    /**
     * @return how many ticks the interval spans, saturating rather than overflowing
     */
    long tickCount() {
        long span = lastTickIndex - firstTickIndex;
        return span < 0L ? Long.MAX_VALUE : span + 1L;
    }
}

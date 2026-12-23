package com.cpz.sim.datacenter.factory;

/**
 * How much of its own past a site keeps in memory.
 *
 * <p>Two windows, bounded independently and both counted in <b>confirmed ticks</b>, never in
 * minutes or in bytes:
 * <ul>
 *   <li>the <b>full</b> window keeps whole publications, with every rack, column, server, cooling
 *       unit and zone the tick captured. It answers the questions that need detail, and it is the
 *       expensive one: a publication costs on the order of 360 bytes per installed server;</li>
 *   <li>the <b>reduced</b> window keeps the projected points: site, rooms and aisles, numbers only.
 *       Its cost does not depend on how many servers the site has.</li>
 * </ul>
 *
 * <p>The defaults are 60 full ticks and 525 600 reduced ones, which at one minute per tick is an
 * hour of detail and a year of reduced metrics.
 *
 * <h2>Why the reduced window may not be the shorter one</h2>
 * <p>Every confirmed tick enters both windows, so the reduced series also covers the ticks the
 * full one is holding. That is what keeps a query from finding a hole in the recent past. A
 * reduced window shorter than the full one would open exactly such a hole, right where the history
 * is richest, so the policy refuses it when it is built rather than letting a query discover it
 * later.
 *
 * <h2>Nothing is reserved up front</h2>
 * <p>A policy is a bound, not an allocation. A year-long reduced window does not reserve a year of
 * anything: the store grows towards the bound as ticks arrive and stops there.
 *
 * @param fullWindowTicks    how many whole publications to keep, {@code >= 0}
 * @param reducedWindowTicks how many reduced points to keep, at least {@code fullWindowTicks}
 */
record SiteHistoryPolicy(int fullWindowTicks, int reducedWindowTicks) {

    /** An hour of detail at one minute per tick. */
    static final int DEFAULT_FULL_WINDOW_TICKS = 60;

    /** A year of reduced metrics at one minute per tick: 365 days of 1 440 ticks. */
    static final int DEFAULT_REDUCED_WINDOW_TICKS = 525_600;

    SiteHistoryPolicy {
        if (fullWindowTicks < 0)
            throw new IllegalArgumentException("fullWindowTicks must be >= 0: " + fullWindowTicks);
        if (reducedWindowTicks < 0)
            throw new IllegalArgumentException("reducedWindowTicks must be >= 0: "
                    + reducedWindowTicks);
        if (reducedWindowTicks < fullWindowTicks)
            throw new IllegalArgumentException("the reduced window must cover at least the ticks the"
                    + " full one holds, or a query would find a hole in the recent past: full="
                    + fullWindowTicks + " ticks, reduced=" + reducedWindowTicks + " ticks");
    }

    /**
     * @return 60 full ticks and 525 600 reduced ones
     */
    static SiteHistoryPolicy defaults() {
        return new SiteHistoryPolicy(DEFAULT_FULL_WINDOW_TICKS, DEFAULT_REDUCED_WINDOW_TICKS);
    }

    /**
     * @return a policy that keeps nothing, for a run that wants no history at all
     */
    static SiteHistoryPolicy none() {
        return new SiteHistoryPolicy(0, 0);
    }

    /**
     * @return whether anything at all is kept
     */
    boolean retainsAnything() {
        return reducedWindowTicks > 0;
    }

    /**
     * @return whether whole publications are kept, which is what the detailed queries need
     */
    boolean retainsFullSnapshots() {
        return fullWindowTicks > 0;
    }
}

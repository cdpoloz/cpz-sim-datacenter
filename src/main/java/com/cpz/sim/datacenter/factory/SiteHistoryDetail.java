package com.cpz.sim.datacenter.factory;

/**
 * The level a history answer was read at.
 *
 * <p>A level is not a preference: it says which window had to hold the tick for the answer to
 * exist. {@link #SITE}, {@link #ROOM} and {@link #AISLE} come out of the reduced window, which is
 * the long one. {@link #COLUMN}, {@link #RACK} and {@link #SERVER} come out of the full window,
 * which is the short one, because nothing smaller than a room survives the projection.
 *
 * <p>A page always reports the level it was answered at, and it is always the level that was
 * asked for. A detailed question whose ticks have left the full window comes back with fewer
 * samples, never with reduced ones wearing the detailed label.
 */
enum SiteHistoryDetail {

    /** The whole site, one row per tick, from the reduced window. */
    SITE,

    /** One room, one row per tick, from the reduced window. */
    ROOM,

    /** One aisle of one room, from the reduced window. */
    AISLE,

    /** One column of one room, from the retained publications. */
    COLUMN,

    /** One rack of one room, from the retained publications. */
    RACK,

    /** One server of one room, from the retained publications. */
    SERVER;

    /**
     * @return whether this level is read from the full window, and therefore expires with it
     */
    boolean needsFullSnapshots() {
        return this == COLUMN || this == RACK || this == SERVER;
    }
}

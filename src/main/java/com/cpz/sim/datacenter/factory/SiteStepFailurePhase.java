package com.cpz.sim.datacenter.factory;

/**
 * Where a site step attempt was when it failed.
 *
 * <p>A phase is decided by the <b>point of execution</b> the attempt had reached, never by the text of
 * a message or by the type of the exception. Two failures of the same type in different places carry
 * different phases, and the same place always reports the same phase whatever was thrown there.
 *
 * <p>The order below is the order an attempt goes through them. The three advancing phases repeat once
 * per room, and so does {@link #ROOM_CAPTURE}, which runs its own traversal after every room advanced.
 * The last phase is the only global one: it names no room because it is about the site as a whole.
 *
 * @author CPZ
 */
enum SiteStepFailurePhase {

    /**
     * Computing the tick to ask the rooms for, from the last confirmed global tick.
     *
     * <p>Nothing was advanced and there is no complete target: no room is involved and every room is
     * still pending.
     */
    TARGET_PREPARATION,

    /**
     * Checking that every room stands on the last confirmed global tick, before advancing any of them.
     *
     * <p>No room ran, so the completed rooms are none and every room is pending, <b>including the one
     * this failure names</b>: that room identifies the discrepancy, it is not a room that failed to run.
     */
    ROOM_READINESS_CHECK,

    /** Running one room: its {@code step()} threw. */
    ROOM_EXECUTION,

    /** Checking the tick one room returned from its {@code step()}, which did not match the target. */
    RETURNED_TICK_CHECK,

    /** Checking the clock one room reports after returning, which did not match the target. */
    ROOM_CLOCK_CHECK,

    /**
     * Taking the capture of one room, after <b>every</b> room of the site already advanced.
     *
     * <p>It covers the three things one entry of that second traversal does: checking that the key and
     * the identity of the session it holds are the same room, checking that the live clock of that room
     * still stands on the target, and asking it for its capture. The room it names is the one being
     * captured, and because the advancing traversal finished before this phase begins, every room is a
     * completed one and none is pending — the failing capture included.
     */
    ROOM_CAPTURE,

    /**
     * Building, validating and aggregating the site snapshot out of the captures of every room.
     *
     * <p>This is a failure of the <b>site</b>, not of a room: by now every room advanced and every
     * capture was taken, and what failed is the candidate as a whole. No room is named, because naming
     * one would attribute to it a failure that belongs to the set, and every room counts as completed.
     */
    SITE_SNAPSHOT_ASSEMBLY
}

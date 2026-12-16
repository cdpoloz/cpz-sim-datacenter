package com.cpz.sim.datacenter.factory;

/**
 * Where a site step attempt was when it failed.
 *
 * <p>A phase is decided by the <b>point of execution</b> the attempt had reached, never by the text of
 * a message or by the type of the exception. Two failures of the same type in different places carry
 * different phases, and the same place always reports the same phase whatever was thrown there.
 *
 * <p>The order below is the order an attempt goes through them. The three room-scoped phases repeat
 * once per room, and only those name a room that was being advanced.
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
    ROOM_CLOCK_CHECK
}

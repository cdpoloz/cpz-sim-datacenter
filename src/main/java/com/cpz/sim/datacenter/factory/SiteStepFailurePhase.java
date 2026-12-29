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
 * Two of them name no room, for opposite reasons: {@link #TARGET_PREPARATION} because no room has been
 * reached yet, and {@link #SITE_SNAPSHOT_ASSEMBLY} because it is about the site as a whole. The other
 * five are reached with one room in hand, and the one they name is the room they were on.
 *
 * <p>Where the phase falls also says what the attempt had captured, which
 * {@link SiteStepFailure#capturedRooms()} reports: nothing at all in the five phases before
 * {@link #ROOM_CAPTURE}, because capturing starts only after every room advanced.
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

    /**
     * Checking, before any engine of the tick runs, that every replayed room can answer the
     * instant this tick asks for. Nothing has advanced or been consumed when it fires.
     */
    DATASET_PRECHECK,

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
     *
     * <p>Advancing is not capturing, though: the room this phase names is where the capture traversal
     * stopped, so whichever of those three things failed, its capture was not obtained and it is the
     * one room past the end of {@link SiteStepFailure#capturedRooms()}.
     */
    ROOM_CAPTURE,

    /**
     * Building, validating and aggregating the site snapshot out of the captures of every room.
     *
     * <p>This is a failure of the <b>site</b>, not of a room: by now every room advanced and every
     * capture was taken, and what failed is the candidate as a whole. No room is named, because naming
     * one would attribute to it a failure that belongs to the set, and every room counts as completed
     * and as captured: a candidate the site refuses does not take those captures back.
     */
    SITE_SNAPSHOT_ASSEMBLY,

    /**
     * The candidate was being written into the site's own history, after it had been assembled and
     * validated and before the tick was confirmed. Every room advanced and every room was captured;
     * nothing was published and nothing entered the history.
     */
    HISTORY_RECORD,

    /**
     * The attempt stopped before any room ran, because the durable archive had a failure nobody
     * had resolved. Nothing advanced, nothing was captured and nothing was published: the site
     * refuses to run further ahead of a disk it already knows it cannot write.
     */
    ARCHIVE_BARRIER,

    /**
     * Room in the durable archive was being taken for the candidate, which is the last thing that
     * can fail before a tick is confirmed. Every room advanced and every room was captured;
     * nothing was published, nothing entered the history and nothing was queued.
     */
    ARCHIVE_RESERVATION
}

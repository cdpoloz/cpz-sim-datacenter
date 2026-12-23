package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

/**
 * Watches the stages a site goes through where no source is read, by value only.
 *
 * <p>Advancing a site can be watched from the outside, through {@link WorkloadReadObserver}: a room
 * that runs reads its sources, and a reader can tell which room executed which tick and make one of
 * them fail. What happens <b>after</b> the last room returns cannot, and neither can a rebuild.
 * Capturing a room reads no source, assembling the candidate reads nothing at all, rebuilding reads no
 * source either, and all three only fail on invariants that a coordinator satisfies by construction.
 * This is the single internal seam that makes those stages observable, so that the guarantees around
 * them can be tested at the point where they really happen instead of being argued about.
 *
 * <p>It is given immutable values and nothing else: the identity of a room, a tick, a phase. No session,
 * capture, snapshot, map, model, engine, composition or source is ever handed to it, and it returns
 * nothing, so observing can neither reach mutable simulation state nor substitute a value the site
 * computed. What a room captures and what the site aggregates is decided by the real code alone.
 *
 * <h2>When it is called</h2>
 * <p>Every notification happens <b>immediately before</b> the operation it announces, on the thread
 * driving the site, with the attempt already standing in the phase of that operation. Throwing from
 * one of them therefore fails the attempt exactly where that operation would have failed, which is
 * what makes it useful; it is not the same as a failure raised <em>inside</em> the operation, and the
 * two must not be confused when reading a diagnosis.
 *
 * <p>It is <b>not reentrant</b>: an implementation must not advance or rebuild a site from inside it,
 * and nothing here is synchronized, matching the single-threaded use of a coordinator. The coordinator
 * enforces that rather than trusting it — an advance or a rebuild started from any of these callbacks
 * is rejected with an {@link IllegalStateException} before it touches anything, and that rejection is
 * not an attempt: it diagnoses nothing and leaves the operation in progress protected. An observer may
 * swallow it and return, which lets that operation finish, or let it escape, which fails that
 * operation and only that one, in the stage it was really in. Reading the site is always allowed, and
 * what it reports is the publication that has not been replaced yet.
 *
 * <p>A site built without an observer carries no observation at all and pays nothing per room.
 *
 * @author CPZ
 */
interface SitePublicationObserver {

    /** The observation a site carries when none was supplied: no call site pays for it. */
    SitePublicationObserver NONE = new SitePublicationObserver() { };

    /**
     * Reports that one room is about to be asked for the capture of the step it just completed.
     *
     * <p>Every room of the site has already advanced and been verified when this runs, and the rooms
     * are visited in declaration order.
     *
     * @param room identity of the room about to be captured
     * @param tick the completed tick the capture is expected to describe
     */
    default void beforeCapture(RoomCode room, SimulationTick tick) {
    }

    /**
     * Reports that the captures of every room are about to be assembled into a site snapshot.
     *
     * <p>This is about the site, not a room: every capture has been taken, and what follows validates
     * and aggregates them as a whole.
     *
     * @param tick the completed tick the candidate snapshot is expected to carry
     */
    default void beforeAssembly(SimulationTick tick) {
    }

    /**
     * Called once the candidate exists and before it is offered to the site's own history, which is
     * the last thing that can fail before the tick is confirmed.
     *
     * @param tick the tick being prepared
     */
    default void beforeHistoryRecord(SimulationTick tick) {
    }

    /**
     * Reports that a rebuild is about to enter one of its two stages.
     *
     * <p>It is called from inside the stage it announces, so throwing from here fails the rebuild in
     * that very phase: before the sessions are assembled, or before the candidate is checked. In both
     * cases nothing of the coordinator has been replaced yet, which is exactly what a failed restart
     * must leave behind.
     *
     * @param stage the stage the rebuild is entering
     */
    /**
     * Called once the history has taken the candidate and before room is taken in the durable
     * archive, which is the last thing that can fail before the tick is confirmed.
     *
     * @param tick the tick being prepared
     */
    default void beforeArchiveReservation(SimulationTick tick) {
    }

    default void beforeRestartStage(SiteRestartFailurePhase stage) {
    }
}

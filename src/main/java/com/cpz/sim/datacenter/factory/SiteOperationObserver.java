package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

/**
 * Watches the two edges of the <b>execution</b> phase of a targeted operation.
 *
 * <p>A targeted order reads no input source and takes no capture, so neither
 * {@link WorkloadReadObserver} nor {@link SitePublicationObserver} ever runs during one. Without a
 * seam of its own there would be no way, from inside this package, to watch the moment a change is
 * made — or to make one fail on purpose — and the guarantee that matters most about a targeted
 * order is precisely what happens when it fails <em>after</em> it has begun.
 *
 * <p>The two methods bracket the change itself and nothing else. Validation is already over by the
 * time {@link #beforeMutation} runs: the guards admitted the site, the room resolved, the entity
 * resolved and the transition was allowed. {@link #afterMutation} runs once the change has really
 * been made, which is the only place from which a failure can be shown not to be a rollback: the
 * entity has moved, the site stops, and nothing pretends to put it back.
 *
 * <p><b>Both are inside the execution phase.</b> An exception thrown from either is treated exactly
 * like one thrown by the change itself — the site becomes {@code FAILED} and keeps a
 * {@link SiteOperationFailure} — because the phase is decided by the point of execution and not by
 * where an exception happened to come from. An observer that returns normally changes nothing.
 *
 * <p>Observation is synchronous and not reentrant: it runs on the thread that owns the site, in the
 * middle of an operation, and an observer must not start an advance, a rebuild or another operation
 * from within it. {@link #NONE} is the implementation a site uses unless code inside the package
 * supplied another; it holds nothing and does nothing.
 *
 * @author CPZ
 */
interface SiteOperationObserver {

    /** An observer that watches nothing, which is what every site uses by default. */
    SiteOperationObserver NONE = new SiteOperationObserver() {
    };

    /**
     * Called once validation has passed and immediately before the change is made.
     *
     * @param operation the order about to be carried out
     * @param room the room it was resolved in
     */
    default void beforeMutation(SiteOperationKind operation, RoomCode room) {
    }

    /**
     * Called once the change has been made, and before the operation returns.
     *
     * <p>Throwing from here leaves a change that really happened behind a site that has stopped,
     * which is exactly the situation D9 describes and refuses to paper over.
     *
     * @param operation the order that was carried out
     * @param room the room it was carried out in
     */
    default void afterMutation(SiteOperationKind operation, RoomCode room) {
    }
}

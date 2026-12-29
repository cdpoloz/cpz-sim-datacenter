package com.cpz.sim.datacenter.factory;

/**
 * When an observation turned out not to be there.
 *
 * <p>The same question is asked twice, for different reasons, and a diagnosis says which of the two
 * it answers. The run checks the whole interval once, before anything exists, so that it never
 * starts a site it cannot finish; and it checks each tick again just before that tick runs, so that
 * nothing advances on an input that is no longer available.
 *
 * @author CPZ
 */
enum SiteDatasetAvailabilityPhase {

    /** Checking the whole interval, before any session, engine or clock exists. */
    PREPARATION,

    /** Checking one tick, before the first engine of that tick runs. */
    TICK
}

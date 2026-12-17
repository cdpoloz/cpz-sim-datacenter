package com.cpz.sim.datacenter.factory;

/**
 * Where a site restart was when it failed.
 *
 * <p>Like {@link SiteStepFailurePhase}, a phase is decided by the <b>point of execution</b> the restart
 * had reached, never by the text of a message or by the type of what was thrown. Both phases happen on
 * a candidate set of sessions that the coordinator has not adopted, so a restart that fails in either
 * of them leaves the site exactly as it found it.
 *
 * @author CPZ
 */
enum SiteRestartFailurePhase {

    /** Building the candidate sessions of every room from the original definition, step and policy. */
    ASSEMBLY,

    /** Checking the candidate against the site declaration and against the origin of logical time. */
    VERIFICATION
}

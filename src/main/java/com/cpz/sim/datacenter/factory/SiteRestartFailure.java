package com.cpz.sim.datacenter.factory;

import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Objects;
import java.util.Optional;

/**
 * What is known about one failed restart of a site, as immutable values.
 *
 * <p>It is the restart counterpart of {@link SiteStepFailure} and is kept apart from it on purpose: a
 * failed restart says nothing about an advance, and it must not overwrite what an advance reported. A
 * coordinator can hold both at once, one from the attempt that stopped it and one from a restart that
 * could not rebuild it.
 *
 * <p>Nothing here describes rooms. A restart fails while the candidate sessions are being built or
 * checked, so there is no traversal, no completed room and no pending one, and <b>no room code is
 * guessed out of a message</b>: whichever room the assembly stage was on is reported by that stage, in
 * its own exception, which stays reachable because the original exception is propagated unwrapped.
 *
 * <p>Like {@link SiteStepFailure} it holds no {@link Throwable} and no mutable reference: only the type
 * and the message of the cause, a state, a tick and a phase, all immutable values.
 *
 * @param phase where the restart was, decided by the point of execution
 * @param previousState state the site was in when the restart was asked for
 * @param lastCompletedTick last global tick confirmed before the restart, which the failure leaves
 *        untouched
 * @param causeType runtime type of the original exception
 * @param causeMessage message of the original exception, absent when it had none
 *
 * @author CPZ
 */
record SiteRestartFailure(
        SiteRestartFailurePhase phase,
        DatacenterSiteCoordinator.State previousState,
        SimulationTick lastCompletedTick,
        Class<? extends RuntimeException> causeType,
        Optional<String> causeMessage
) {

    /**
     * Creates a restart diagnosis.
     *
     * @throws NullPointerException if any component is {@code null}
     */
    SiteRestartFailure {
        Objects.requireNonNull(phase, "phase cannot be null");
        Objects.requireNonNull(previousState, "previousState cannot be null");
        Objects.requireNonNull(lastCompletedTick, "lastCompletedTick cannot be null");
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
    }

    /**
     * Returns a one-line description for a person reading a log.
     *
     * <p>A rendering of the components, not the contract: code reads the components.
     *
     * @return the description of this failed restart
     */
    String describe() {
        StringBuilder text = new StringBuilder("site restart failed during ").append(phase)
                .append(": asked from ").append(previousState)
                .append(", last confirmed tick ").append(lastCompletedTick.index())
                .append("; caused by ").append(causeType.getName());
        causeMessage.ifPresent(message -> text.append(": ").append(message));
        return text.toString();
    }
}

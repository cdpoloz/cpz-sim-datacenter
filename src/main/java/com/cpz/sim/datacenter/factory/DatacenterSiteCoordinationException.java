package com.cpz.sim.datacenter.factory;

import java.util.Objects;

/**
 * Thrown when a site step attempt fails, carrying what is known about the failure.
 *
 * <p>It is the single exception a failed advance of a site produces, and it always wraps <b>exactly
 * once</b>: {@link #getCause()} is the original exception, the very instance the failing layer threw,
 * neither copied nor wrapped a second time. Its message is a rendering of {@link #failure()} meant for
 * a person; code reads the components of the diagnosis instead.
 *
 * <p>This exception belongs to advancing a site. Building one keeps reporting its own failures with
 * their own types, messages and causes, and a rejected call on a site that already failed is not an
 * attempt, so it does not produce one either.
 *
 * @author CPZ
 */
final class DatacenterSiteCoordinationException extends RuntimeException {

    private final transient SiteStepFailure failure;

    /**
     * Creates the exception of a failed attempt.
     *
     * @param failure immutable diagnosis of the attempt
     * @param cause original exception, kept as the direct cause
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    DatacenterSiteCoordinationException(SiteStepFailure failure, Throwable cause) {
        super(Objects.requireNonNull(failure, "failure cannot be null").describe(),
                Objects.requireNonNull(cause, "cause cannot be null"));
        this.failure = failure;
    }

    /**
     * Returns the diagnosis of the attempt that failed.
     *
     * @return the same immutable diagnosis the coordinator retains
     */
    SiteStepFailure failure() {
        return failure;
    }
}

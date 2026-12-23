package com.cpz.sim.datacenter.factory;

import java.util.Objects;

/**
 * Thrown when a targeted operation fails after its execution had begun.
 *
 * <p>It wraps <b>exactly once</b>: {@link #getCause()} is the original exception, the very instance
 * the failing layer threw. Its message renders {@link #failure()} for a person; code reads the
 * components of the diagnosis instead.
 *
 * <p>Catching it means the site has been stopped and requires a global restart, and that the entity
 * the operation addressed may hold a partial change. It is <b>not</b> the exception of a refused
 * request — that is {@link SiteOperationRejectedException}, which leaves the site untouched and
 * usable — and it is not the exception of a failed advance either, which keeps its own type and its
 * own diagnosis. The three never replace one another.
 *
 * @author CPZ
 */
final class DatacenterSiteOperationException extends RuntimeException {

    private final transient SiteOperationFailure failure;

    /**
     * Creates the exception of a failed execution.
     *
     * @param failure immutable diagnosis of the operation
     * @param cause original exception, kept as the direct cause
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    DatacenterSiteOperationException(SiteOperationFailure failure, Throwable cause) {
        super(Objects.requireNonNull(failure, "failure cannot be null").describe(),
                Objects.requireNonNull(cause, "cause cannot be null"));
        this.failure = failure;
    }

    /**
     * Returns the diagnosis of the operation that failed.
     *
     * @return the same immutable diagnosis the coordinator retains
     */
    SiteOperationFailure failure() {
        return failure;
    }
}

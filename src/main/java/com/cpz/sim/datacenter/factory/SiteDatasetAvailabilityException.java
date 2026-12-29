package com.cpz.sim.datacenter.factory;

import java.util.Objects;

/**
 * Thrown when a run asked a workbook for an instant it cannot answer.
 *
 * <p>It carries the whole diagnosis and the original failure as its cause. Nothing is advanced,
 * consumed or published before it is thrown: the check that raises it reads the selected
 * observations and nothing else.
 *
 * @author CPZ
 */
final class SiteDatasetAvailabilityException extends IllegalStateException {

    private final transient SiteDatasetAvailabilityFailure failure;

    /**
     * @param failure what was asked for and could not be answered
     * @param cause the failure the selection raised
     *
     * @throws NullPointerException if either argument is {@code null}
     */
    SiteDatasetAvailabilityException(SiteDatasetAvailabilityFailure failure, Throwable cause) {
        super(Objects.requireNonNull(failure, "failure cannot be null").describe(),
                Objects.requireNonNull(cause, "cause cannot be null"));
        this.failure = failure;
    }

    /**
     * What was asked for and could not be answered.
     *
     * @return the diagnosis
     */
    SiteDatasetAvailabilityFailure failure() {
        return failure;
    }
}

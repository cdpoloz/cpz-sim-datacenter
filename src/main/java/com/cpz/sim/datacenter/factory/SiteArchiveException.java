package com.cpz.sim.datacenter.factory;

import java.io.Serial;
import java.util.Objects;
import java.util.Optional;

/**
 * Something the archive could not do, said plainly enough to decide what to do next.
 *
 * <p>It never means the simulation is wrong: the ticks it describes were confirmed and published
 * in memory before the archive was ever asked. What it means is that the <b>durable</b> copy of
 * them is not where it was supposed to be, and {@link #durablePath()} says which file the attempt
 * was about when there is one.
 */
final class SiteArchiveException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient Optional<String> durablePath;

    /**
     * @param message what went wrong
     */
    SiteArchiveException(String message) {
        this(message, Optional.empty(), null);
    }

    /**
     * @param message what went wrong
     * @param cause   the exception underneath, if any
     */
    SiteArchiveException(String message, Throwable cause) {
        this(message, Optional.empty(), cause);
    }

    /**
     * @param message     what went wrong
     * @param durablePath the file the attempt was about
     * @param cause       the exception underneath, if any
     */
    SiteArchiveException(String message, Optional<String> durablePath, Throwable cause) {
        super(message, cause);
        this.durablePath = Objects.requireNonNull(durablePath, "durablePath cannot be null");
    }

    /**
     * @return the file the attempt was about, empty when the failure was not about one
     */
    Optional<String> durablePath() {
        return durablePath;
    }
}

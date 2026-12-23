package com.cpz.sim.datacenter.factory;

import java.util.Objects;
import java.util.Optional;

/**
 * What the background writer could not make durable, and where the archive stood when it happened.
 *
 * <p>A failure here says nothing about the simulation. The tick it names was confirmed and
 * published in memory before the writer ever saw it, and it stays confirmed: nothing is rolled
 * back, no tick is taken away and the history in memory is untouched. What is missing is the copy
 * on disk.
 *
 * <p>The failed unit is <b>kept</b>, at the head of the queue, together with everything that was
 * waiting behind it. A controlled retry takes them from there, in order and without writing
 * anything twice.
 *
 * @param tickIndex          the tick whose publication the writer was handling
 * @param durableTickIndex   the last tick that is certainly on disk for every room, 0 when none is
 * @param pendingCount       how many publications are still waiting, the failed one included
 * @param causeType          the type of the exception the writer raised
 * @param causeMessage       its message, empty when it has none or refused to give one
 * @param durablePath        the file the attempt was about, when it was about one
 */
record SiteArchiveFailure(
        long tickIndex,
        long durableTickIndex,
        int pendingCount,
        Class<? extends RuntimeException> causeType,
        Optional<String> causeMessage,
        Optional<String> durablePath
) {

    SiteArchiveFailure {
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
        Objects.requireNonNull(durablePath, "durablePath cannot be null");
        if (tickIndex < 1L) throw new IllegalArgumentException("tickIndex must be >= 1: " + tickIndex);
        if (durableTickIndex < 0L)
            throw new IllegalArgumentException("durableTickIndex must be >= 0: " + durableTickIndex);
        if (pendingCount < 0)
            throw new IllegalArgumentException("pendingCount must be >= 0: " + pendingCount);
    }

    /**
     * Builds a failure from the exception the writer raised, reading its message defensively.
     *
     * @param tickIndex        the tick being written
     * @param durableTickIndex the last tick certainly on disk
     * @param pendingCount     how many publications are waiting
     * @param cause            what the writer threw
     * @return the failure
     */
    static SiteArchiveFailure of(long tickIndex, long durableTickIndex, int pendingCount,
            RuntimeException cause) {
        Objects.requireNonNull(cause, "cause cannot be null");
        Optional<String> path = cause instanceof SiteArchiveException archive
                ? archive.durablePath()
                : Optional.empty();
        return new SiteArchiveFailure(tickIndex, durableTickIndex, pendingCount, cause.getClass(),
                messageOf(cause), path);
    }

    private static Optional<String> messageOf(RuntimeException cause) {
        try {
            return Optional.ofNullable(cause.getMessage());
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * @return a one-line description for a person reading a log
     */
    String describe() {
        StringBuilder text = new StringBuilder("the site archive failed on tick ").append(tickIndex)
                .append("; the last tick certainly on disk is ").append(durableTickIndex)
                .append(" and ").append(pendingCount).append(" publications are still waiting")
                .append("; caused by ").append(causeType.getName());
        causeMessage.ifPresent(message -> text.append(": ").append(message));
        durablePath.ifPresent(path -> text.append("; at ").append(path));
        return text.toString();
    }
}

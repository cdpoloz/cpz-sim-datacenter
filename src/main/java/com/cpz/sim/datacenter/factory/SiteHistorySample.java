package com.cpz.sim.datacenter.factory;

import java.util.Objects;

/**
 * One value of one tick, with the tick it belongs to.
 *
 * <p>A sample carries its own time so a page can be read without counting positions, and so that
 * a gap - a tick the window no longer holds - is visible as a missing index rather than as a
 * silently shorter list.
 *
 * @param <T>            what was measured
 * @param tickIndex      the confirmed tick, {@code >= 1}
 * @param elapsedSeconds simulated time at the end of that tick
 * @param value          the measurement
 */
record SiteHistorySample<T>(long tickIndex, double elapsedSeconds, T value) {

    SiteHistorySample {
        Objects.requireNonNull(value, "value cannot be null");
        if (tickIndex < 1L)
            throw new IllegalArgumentException("a sample describes a confirmed tick: " + tickIndex);
        if (!Double.isFinite(elapsedSeconds) || elapsedSeconds < 0.0)
            throw new IllegalArgumentException("elapsedSeconds must be finite and >= 0: "
                    + elapsedSeconds);
    }
}

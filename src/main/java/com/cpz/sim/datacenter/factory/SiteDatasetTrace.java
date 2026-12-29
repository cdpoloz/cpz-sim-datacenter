package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * What one server was observed to be, what it was actually given, and what the simulation made of
 * it, at one confirmed tick.
 *
 * <p>Three different things, kept apart because conflating any two of them loses the question
 * worth asking. The <b>observation</b> is the source row, exactly as the workbook carried it, with
 * its own timestamp, its quality and its provenance. The <b>consumed</b> value is the authoritative
 * metric that reached the model, and it is <em>absent</em> when the input was eligible but not
 * taken: an installed server that is offline has an observation and consumes nothing. The
 * <b>result</b> is what the room ended the tick with, which is not the observation even when the
 * input was consumed, because the rest of the composition runs afterwards.
 *
 * <h2>Two instants</h2>
 * <p>{@code requestedUtc} is the instant the run's grid named for this tick; {@code sourceUtc} is
 * the instant of the observation that answered it, at or before it and within the room's
 * retention. They are equal only when the grid landed exactly on a sample.
 *
 * <p>Nothing here is stored by the site. A trace is derived on demand from the imported
 * observations and from the snapshot the tick published, so no series is duplicated into a snapshot
 * or a history, and a tick that never confirmed has no trace at all.
 *
 * @param room the room the server belongs to
 * @param server the installed server, by its local identity
 * @param tickIndex the confirmed tick this describes
 * @param requestedUtc the instant the grid named for that tick
 * @param sourceUtc the instant of the observation that answered it
 * @param metric the field this room's effective mode replays
 * @param observation the source row, whole and unmodified
 * @param consumed the value that reached the model, or empty when the input was not consumed
 * @param status the hardware status the published snapshot recorded
 * @param resultUtilizationFraction the utilization the room ended the tick with
 * @param resultPowerWatts the electrical power the room ended the tick with
 *
 * @author CPZ
 */
record SiteDatasetTrace(
        RoomCode room,
        ServerLocation server,
        long tickIndex,
        Instant requestedUtc,
        Instant sourceUtc,
        String metric,
        DatasetRow observation,
        OptionalDouble consumed,
        HardwareStatus status,
        double resultUtilizationFraction,
        double resultPowerWatts
) {

    /**
     * @throws NullPointerException if any reference component is {@code null}
     * @throws IllegalArgumentException if {@code tickIndex} is below one, or if the source instant
     *         is after the instant that was asked for
     */
    SiteDatasetTrace {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
        Objects.requireNonNull(requestedUtc, "requestedUtc cannot be null");
        Objects.requireNonNull(sourceUtc, "sourceUtc cannot be null");
        Objects.requireNonNull(metric, "metric cannot be null");
        Objects.requireNonNull(observation, "observation cannot be null");
        Objects.requireNonNull(consumed, "consumed cannot be null");
        Objects.requireNonNull(status, "status cannot be null");
        if (tickIndex < 1)
            throw new IllegalArgumentException("a trace describes a confirmed tick, not " + tickIndex);
        if (sourceUtc.isAfter(requestedUtc))
            throw new IllegalArgumentException("the observation of " + sourceUtc + " is after the "
                    + requestedUtc + " that was asked for");
    }

    /**
     * How long the observation had been held when it was used.
     *
     * @return the age of the sample at the instant it answered, never negative
     */
    java.time.Duration age() {
        return java.time.Duration.between(sourceUtc, requestedUtc);
    }

    /**
     * Whether the input was taken, as opposed to merely being available.
     *
     * @return {@code true} when a value reached the model
     */
    boolean wasConsumed() {
        return consumed.isPresent();
    }

    /**
     * The origin the workbook declared for this observation.
     *
     * @return the {@code provenance} of the source row, when it declared one as text
     */
    Optional<String> provenance() {
        return Optional.ofNullable(observation.text("provenance"));
    }

    /**
     * The quality the workbook declared for this observation.
     *
     * @return the {@code quality} of the source row, when it declared one as text
     */
    Optional<String> quality() {
        return Optional.ofNullable(observation.text("quality"));
    }

    /**
     * The other metric of the same row, the one this run did not replay.
     *
     * @return the recorded value of the metric that is not authoritative here, when the row has it
     */
    OptionalDouble otherObservedMetric() {
        Double value = observation.number("electricalPowerWatts".equals(metric)
                ? "utilizationFraction" : "electricalPowerWatts");
        return value == null ? OptionalDouble.empty() : OptionalDouble.of(value);
    }

    /**
     * One line a person can read.
     *
     * @return the description
     */
    String describe() {
        return "room '" + room.value() + "' server '" + server.code() + "' tick " + tickIndex
                + ": asked " + requestedUtc + ", observed " + sourceUtc + " (age " + age() + "), "
                + metric + " = " + (consumed.isPresent() ? consumed.getAsDouble() : "not consumed")
                + ", status " + status + ", result " + resultUtilizationFraction + " and "
                + resultPowerWatts + " W";
    }
}

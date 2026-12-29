package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * The one observation a run asked for and did not get, said as precisely as it can be said.
 *
 * <p>Immutable and read by field. It names the phase, the room, the server, the point of the grid,
 * the absolute instant that was asked for and the metric that would have been read, and it carries
 * the context of the workbook behind it - its path, its declared identity, its retention and the
 * origin of its series - so that the reason can be told apart without opening anything. The
 * original failure is kept the way {@link SiteStepFailure} keeps one: its type and its message.
 *
 * <p>Nothing here is inferred. The instant is the one the grid names, not one derived from the
 * engine's elapsed time or from where the workbook happens to start, and the three are different
 * clocks that this record keeps apart.
 *
 * @param phase whether the whole interval or one tick was being checked
 * @param room the room whose series was asked
 * @param server the installed server whose series was asked
 * @param point the point of the grid, from {@code 1} to the run's point count
 * @param requestedUtc the absolute instant that point names
 * @param metric the field the room's effective mode would have read
 * @param workbook the file the observations came from
 * @param datasetId the identity the run declared for that workbook
 * @param maximumHold how long one observation of that room stays usable, exclusive
 * @param datasetOrigin the earliest observed instant of that workbook
 * @param causeType the type of the failure the selection raised
 * @param causeMessage its message, when it had one and could produce it
 *
 * @author CPZ
 */
record SiteDatasetAvailabilityFailure(
        SiteDatasetAvailabilityPhase phase,
        RoomCode room,
        ServerLocation server,
        int point,
        Instant requestedUtc,
        String metric,
        Path workbook,
        String datasetId,
        Duration maximumHold,
        Instant datasetOrigin,
        Class<? extends RuntimeException> causeType,
        Optional<String> causeMessage
) {

    /**
     * @throws NullPointerException if any component is {@code null}
     * @throws IllegalArgumentException if {@code point} is below one
     */
    SiteDatasetAvailabilityFailure {
        Objects.requireNonNull(phase, "phase cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
        Objects.requireNonNull(requestedUtc, "requestedUtc cannot be null");
        Objects.requireNonNull(metric, "metric cannot be null");
        Objects.requireNonNull(workbook, "workbook cannot be null");
        Objects.requireNonNull(datasetId, "datasetId cannot be null");
        Objects.requireNonNull(maximumHold, "maximumHold cannot be null");
        Objects.requireNonNull(datasetOrigin, "datasetOrigin cannot be null");
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
        if (point < 1) throw new IllegalArgumentException("point must be at least one");
    }

    /**
     * One line a person can read.
     *
     * @return the description
     */
    String describe() {
        return "no usable observation while " + phase + ": room '" + room.value() + "', server '"
                + server.code() + "', point " + point + " at " + requestedUtc + ", metric " + metric
                + "; dataset '" + datasetId + "' from '" + workbook + "' starts at " + datasetOrigin
                + " and holds a sample for " + maximumHold + " [" + causeType.getName()
                + causeMessage.map(detail -> ": " + detail).orElse("") + "]";
    }
}

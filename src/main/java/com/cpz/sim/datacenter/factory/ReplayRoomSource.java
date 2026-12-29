package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * A room driven by the approved instantaneous server observations of one workbook.
 *
 * <p>One normalised workbook per room, named explicitly. Workbooks are never discovered by
 * scanning a directory and never unified into one file, so two rooms that happen to name the same
 * path are two independent readings of it, each checked against its own link.
 *
 * @param mode the effective input mode; {@code UTILIZATION_DRIVEN} or {@code POWER_DRIVEN}
 * @param workbook the normalised {@code 0.1-proposed} workbook of this room
 * @param binding the exchange link this workbook must satisfy
 * @param maximumHold how long one observation stays usable, exclusive and strictly positive
 *
 * @author CPZ
 */
record ReplayRoomSource(
        DatacenterDataInputMode mode,
        Path workbook,
        RoomDatasetBinding binding,
        Duration maximumHold
) implements RoomDatasetSource {

    /**
     * @throws NullPointerException if any component is {@code null}
     * @throws IllegalArgumentException if {@code mode} is {@code TEMPERATURE_DRIVEN}, or if
     *         {@code maximumHold} is zero or negative
     */
    ReplayRoomSource {
        Objects.requireNonNull(mode, "mode cannot be null");
        Objects.requireNonNull(workbook, "workbook cannot be null");
        Objects.requireNonNull(binding, "binding cannot be null");
        Objects.requireNonNull(maximumHold, "maximumHold cannot be null");
        if (mode == DatacenterDataInputMode.TEMPERATURE_DRIVEN)
            throw new IllegalArgumentException("replay drives ServerSamples only, so it admits"
                    + " UTILIZATION_DRIVEN or POWER_DRIVEN and not TEMPERATURE_DRIVEN");
        if (maximumHold.isZero() || maximumHold.isNegative())
            throw new IllegalArgumentException("maximumHold must be positive");
    }

    @Override
    public boolean isReplay() {
        return true;
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.workload.WorkloadSource;

/**
 * The authoritative input sources of one room, in the shape {@link RoomSimulationSession} expects.
 *
 * <p>Which component is present follows the configured input mode, and the absent one is {@code null}
 * on purpose: a mode never requires the source of another. {@code UTILIZATION_DRIVEN} carries only the
 * workload, {@code POWER_DRIVEN} only the power source, and {@code TEMPERATURE_DRIVEN} neither, because
 * its observed telemetry is resolved from the definition inside the composition.
 *
 * @param workloadSource authoritative workload, or {@code null} when the mode does not use one
 * @param serverPowerInputSource authoritative power, or {@code null} when the mode does not use one
 *
 * @author CPZ
 */
record RoomInputSources(
        WorkloadSource workloadSource,
        ServerPowerInputSource serverPowerInputSource
) {
}

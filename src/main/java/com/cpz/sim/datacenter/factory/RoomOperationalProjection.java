package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;

import java.util.Objects;
import java.util.Optional;

/**
 * Turns one room capture into one {@link RoomOperationalRow}.
 *
 * <p>The projection is pure: it reads a capture that has already been taken, copies figures the room
 * published, and returns a row. It asks no engine, no session and no model anything, it holds no
 * state between calls, and it keeps no reference to the capture it read - the row it returns is
 * numbers, a {@link RoomCode} and nothing else, so the capture is free to be collected the moment
 * the caller lets go of it.
 *
 * <h2>What it does not recompute</h2>
 * <p>Powers, PUE and the capacity figures are copied, not derived again. The room already validated
 * that its facility total is its IT power plus its cooling power and that its PUE is their ratio,
 * and it did so to a tolerance; recomputing them here under a stricter rule would reject captures
 * the model considers sound. The only figures this projection computes itself are the ones the room
 * publishes in pieces: the installed and online counts, which it adds up over the racks, and
 * {@code energyPue}, which is a ratio of accumulated energies the room never publishes as one
 * number.
 *
 * <h2>The one figure it refuses to copy</h2>
 * <p>{@code DatacenterOperationalSnapshot.averageOnlineServerTemperatureCelsius()} falls back to the
 * configured ambient temperature when no server is online, so that the capture keeps a finite value.
 * A series that copied it would publish the ambient reading as if it were a server average. The row
 * reports {@code NaN} instead, which is the same rule the site aggregate already follows, and it
 * keeps the ambient reading in its own field, so nothing is lost.
 *
 * @see RoomOperationalRow
 */
final class RoomOperationalProjection {

    private RoomOperationalProjection() {
        throw new AssertionError("RoomOperationalProjection is a stateless projection and is not"
                + " instantiable");
    }

    /**
     * Projects what one room measured on one confirmed tick.
     *
     * @param roomCode the room the capture belongs to, taken from the run identity and not from the
     *                 capture, because a capture does not know which room asked for it
     * @param step     the capture of a completed tick of that room
     * @return the row of that room and that tick
     * @throws IllegalArgumentException if the capture is of tick 0, or if what it published cannot
     *                                  be projected without inventing a figure
     */
    static RoomOperationalRow project(RoomCode roomCode, DatacenterSimulationStepSnapshot step) {
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        DatacenterOperationalSnapshot operational = step.operationalSnapshot();
        Optional<FacilityEnergySnapshot> ledger = operational.facilityEnergySnapshot();

        long installedServerCount = 0L;
        long onlineServerCount = 0L;
        for (RackOperationalSnapshot rack : operational.racks().values()) {
            installedServerCount = Math.addExact(installedServerCount, rack.installedServerCount());
            onlineServerCount = Math.addExact(onlineServerCount, rack.onlineServerCount());
        }
        if (onlineServerCount > installedServerCount)
            throw new IllegalArgumentException("room '" + roomCode.value() + "' counts more online"
                    + " servers than installed ones: online=" + onlineServerCount + ", installed="
                    + installedServerCount);

        double consumedItEnergyWh = step.energySnapshot().consumedEnergyWh();
        double consumedRoomCoolingEnergyWh = ledger
                .map(FacilityEnergySnapshot::consumedRoomCoolingEnergyWh).orElse(Double.NaN);
        double consumedRackCoolingEnergyWh = ledger
                .map(FacilityEnergySnapshot::consumedRackCoolingEnergyWh).orElse(Double.NaN);
        double consumedCoolingEnergyWh = consumedRoomCoolingEnergyWh + consumedRackCoolingEnergyWh;
        // energyPue hangs off the tick-stage integrator, the same one the site aggregate uses, so a
        // room row and a site row answer the same question. The ledger's own IT accumulator stays in
        // its own field and is never added to this one.
        double energyPue = Double.isNaN(consumedCoolingEnergyWh) || consumedItEnergyWh == 0.0
                ? Double.NaN
                : (consumedItEnergyWh + consumedCoolingEnergyWh) / consumedItEnergyWh;

        Optional<DatacenterOperationalSnapshot.CoolingCapacityTotals> capacity =
                operational.coolingCapacityTotals();
        double usedCoolingCapacityWatts = capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::usedWatts).orElse(Double.NaN);
        double availableCoolingCapacityWatts = capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::availableWatts)
                .orElse(Double.NaN);
        double coolingCapacityUtilization = capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::utilization).orElse(Double.NaN);

        return new RoomOperationalRow(
                roomCode,
                operational.tickIndex(),
                operational.elapsedSeconds(),
                operational.idleItPowerWatts(),
                operational.maxItPowerWatts(),
                operational.currentItPowerWatts(),
                operational.coolingPowerWatts(),
                operational.totalFacilityPowerWatts(),
                operational.pue(),
                consumedItEnergyWh,
                ledger.map(FacilityEnergySnapshot::consumedItEnergyWh).orElse(Double.NaN),
                consumedRoomCoolingEnergyWh,
                consumedRackCoolingEnergyWh,
                energyPue,
                installedServerCount,
                onlineServerCount,
                onlineServerCount == 0L
                        ? Double.NaN
                        : operational.averageOnlineServerTemperatureCelsius(),
                operational.totalItUtilization(),
                usedCoolingCapacityWatts,
                availableCoolingCapacityWatts,
                coolingCapacityUtilization,
                step.temperatureSnapshot().ambientTemperatureCelsius(),
                operational.roomAirTemperatureCelsius()
        );
    }
}

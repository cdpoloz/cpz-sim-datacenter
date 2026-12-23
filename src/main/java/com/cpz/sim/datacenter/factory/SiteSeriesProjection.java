package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Turns one publication of the coordinator into one {@link SiteSeriesPoint}.
 *
 * <p>The projection is pure: it reads a site snapshot that has already been assembled, flattens
 * what it published and returns a point. It advances nothing, captures nothing, consumes no input
 * and keeps no state between calls.
 *
 * <h2>The aisle detail travels with the point</h2>
 * <p>The aisle rows are projected here, from the same captures and in the same pass, and they go
 * into the same point. There is no second series for them to fall behind in.
 *
 * <h2>It does not aggregate again</h2>
 * <p>Every site figure is copied from {@link DatacenterSiteSnapshot#operational()}, which the
 * coordinator built when it confirmed the tick. The compensated sums, the online-weighted averages
 * and the capacity ratio are the aggregators' work and are not repeated here. Repeating them would
 * give the site two answers that could differ in their last bit, and would make the series a second
 * source of truth rather than a view of the first.
 *
 * <h2>What it does check</h2>
 * <p>Identity and time, which the aggregates say nothing about: that the snapshot carries exactly
 * the rooms the run declares, in the declared order, and that every room stands on the tick the
 * snapshot claims. A snapshot of another run, or of a run whose rooms were declared differently,
 * is refused rather than projected under the wrong names.
 *
 * <h2>All or nothing</h2>
 * <p>A point is returned complete or not at all. Every room is projected and every check runs
 * before the point is constructed, so a refusal leaves no half-written point behind and nothing for
 * a caller to mistake for a tick that happened.
 *
 * @see SiteSeriesPoint
 */
final class SiteSeriesProjection {

    private SiteSeriesProjection() {
        throw new AssertionError("SiteSeriesProjection is a stateless projection and is not"
                + " instantiable");
    }

    /**
     * Projects one confirmed tick of one run.
     *
     * @param identity the names of the run the snapshot belongs to
     * @param snapshot the publication of a confirmed tick of that run
     * @return the point of that tick
     * @throws IllegalArgumentException if the snapshot does not belong to that run, if its rooms do
     *                                  not match the declaration in number or in order, or if what
     *                                  it published cannot be projected without inventing a figure
     */
    static SiteSeriesPoint project(SiteSeriesIdentity identity, DatacenterSiteSnapshot snapshot) {
        Objects.requireNonNull(identity, "identity cannot be null");
        Objects.requireNonNull(snapshot, "snapshot cannot be null");
        SimulationTick tick = snapshot.tick();
        if (!identity.timeStep().equals(tick.deltaTime()))
            throw new IllegalArgumentException("the snapshot was taken at a step of " + tick.deltaTime()
                    + " and the run advances at " + identity.timeStep() + "; they are not the same run");

        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = snapshot.rooms();
        List<RoomCode> declared = identity.roomCodes();
        if (captures.size() != declared.size())
            throw new IllegalArgumentException("the snapshot carries " + captures.size() + " rooms and"
                    + " the run declares " + declared.size());
        List<RoomOperationalRow> rooms = new ArrayList<>(declared.size());
        List<AisleOperationalRow> aisles = new ArrayList<>();
        int index = 0;
        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : captures.entrySet()) {
            RoomCode captured = entry.getKey();
            RoomCode expected = declared.get(index);
            if (!expected.equals(captured))
                throw new IllegalArgumentException("the snapshot's room " + index + " is '"
                        + captured.value() + "' where the run declares '" + expected.value()
                        + "'; the series keeps the declared order");
            rooms.add(RoomOperationalProjection.project(expected, entry.getValue()));
            aisles.addAll(AisleOperationalProjection.project(identity, expected, entry.getValue()));
            index++;
        }

        SiteOperationalSnapshot operational = snapshot.operational();
        SiteElectricalSnapshot electrical = operational.electrical();
        SiteServerSnapshot servers = operational.servers();
        SiteCoolingSnapshot cooling = operational.cooling();
        SiteOperationalRow site = new SiteOperationalRow(
                tick.index(),
                tick.elapsedSeconds(),
                electrical.idleItPowerWatts(),
                electrical.maxItPowerWatts(),
                electrical.currentItPowerWatts(),
                electrical.coolingPowerWatts(),
                electrical.totalFacilityPowerWatts(),
                electrical.pue(),
                electrical.consumedItEnergyWh(),
                electrical.consumedCoolingEnergyWh(),
                electrical.consumedFacilityEnergyWh(),
                electrical.energyPue(),
                servers.installedServerCount(),
                servers.onlineServerCount(),
                servers.offlineServerCount(),
                servers.averageOnlineServerTemperatureCelsius(),
                servers.totalItUtilization(),
                orAbsent(cooling.usedCoolingCapacityWatts()),
                orAbsent(cooling.availableCoolingCapacityWatts()),
                orAbsent(cooling.coolingCapacityUtilization())
        );
        return new SiteSeriesPoint(identity, tick.index(), site, rooms, aisles);
    }

    /**
     * Turns the site's way of saying "no room captured this" into the series' way.
     *
     * @param value the figure the aggregate published
     * @return it, or {@code NaN} when it is absent
     */
    private static double orAbsent(OptionalDouble value) {
        return value.isPresent() ? value.orElseThrow() : Double.NaN;
    }
}

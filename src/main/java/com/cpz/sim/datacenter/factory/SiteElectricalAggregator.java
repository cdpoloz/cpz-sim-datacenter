package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;

import java.util.Map;
import java.util.Objects;

/**
 * Adds the electrical figures of the rooms of one completed step into a single site-wide result.
 *
 * <p>Pure and stateless: it reads the captures it is given, computes, and returns. It holds no
 * state between calls, retains nothing of what it read, asks no coordinator or session anything,
 * and never touches a live model. The same map always produces the same
 * {@link SiteElectricalSnapshot}, bit for bit.
 *
 * <h2>Where every figure comes from, and only from there</h2>
 * <p>Each quantity has exactly one source, chosen so that nothing is ever counted twice:
 *
 * <ul>
 *   <li><b>IT power</b> — the three power fields of the room's
 *       {@link DatacenterOperationalSnapshot}, which already aggregate every installed rack;</li>
 *   <li><b>Cooling power</b> — {@link DatacenterOperationalSnapshot#coolingPowerWatts()}, which
 *       already includes dedicated rack equipment alongside room units. Rack captures are
 *       therefore never read here: adding them would count them a second time;</li>
 *   <li><b>Accumulated IT energy</b> — {@code energySnapshot().consumedEnergyWh()}, on every route
 *       and with no exception. It is the one accumulator every room keeps, so the site figure never
 *       depends on a ledger that only some rooms have;</li>
 *   <li><b>Accumulated cooling energy</b> —
 *       {@link DatacenterOperationalSnapshot#consumedCoolingEnergyWh()}, the facility ledger, which
 *       likewise already covers room and rack equipment together.</li>
 * </ul>
 *
 * <p>Nothing else of a room is read. Not the joules of the tick, not removed or rejected heat, not
 * thermal extraction: heat is not electricity, and an energy accumulated over a run is not the
 * power of one instant multiplied by a step. No absence is ever filled in by integrating watts.
 *
 * <h2>Order, and what it is for</h2>
 * <p>The rooms are traversed in the order of the map, which is the declaration order of the site
 * when the map comes from {@link DatacenterSiteSnapshot#rooms()}. Every total is accumulated in that
 * order with a {@link CompensatedSum}, which keeps the part each addition rounds away and folds it
 * back in at the end. The result is deterministic — the same rooms in the same order always give the
 * same bits — and far closer to the exact total than plain addition, which over many rooms drifts by
 * an amount that depends on which room came first.
 *
 * <p>An overflow is never mistaken for an absence: a {@link CompensatedSum} that leaves the finite
 * range reports an infinity and never {@link Double#NaN}, so a broken total cannot be published as a
 * missing one.
 *
 * <h2>Absence</h2>
 * <p>A room that does not report cooling power makes the site's cooling power absent, and with it
 * the facility total and the ratio that depend on it, and nothing further; a room that keeps no
 * facility ledger does the same to the accumulated cooling figures.
 *
 * <p>Absence is recorded as a fact about the site rather than added into the total as
 * {@link Double#NaN}, because {@code NaN} absorbs everything it touches: added into the running
 * sum, it would swallow an overflow of the rooms that did report, and the site would publish a
 * missing figure where it should have reported a broken one. The contributions that exist are
 * therefore summed and checked on their own, and the result is replaced by {@code NaN} only once
 * that subtotal is known to be sound.
 *
 * @author CPZ
 */
final class SiteElectricalAggregator {

    private SiteElectricalAggregator() {
        throw new AssertionError("SiteElectricalAggregator is a stateless aggregator and is not instantiable");
    }

    /**
     * Aggregates the electrical figures of every room of one completed step.
     *
     * @param capturesByRoom one capture per room, traversed in the order of the map
     * @return the site-wide electrical result of that step
     *
     * @throws NullPointerException if the map is {@code null}, or holds a null key or value
     * @throws IllegalArgumentException if the map is empty, if a room reports a figure that is
     *         infinite or negative, or if the resulting site figures are not coherent — which
     *         includes a sum that overflowed to infinity
     */
    static SiteElectricalSnapshot aggregate(Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom) {
        Objects.requireNonNull(capturesByRoom, "capturesByRoom cannot be null");
        if (capturesByRoom.isEmpty()) throw new IllegalArgumentException("capturesByRoom cannot be empty");

        CompensatedSum idleItPowerWatts = new CompensatedSum();
        CompensatedSum maxItPowerWatts = new CompensatedSum();
        CompensatedSum currentItPowerWatts = new CompensatedSum();
        CompensatedSum consumedItEnergyWh = new CompensatedSum();
        CompensatedSum knownCoolingPowerWatts = new CompensatedSum();
        CompensatedSum knownCoolingEnergyWh = new CompensatedSum();
        boolean coolingPowerAbsent = false;
        boolean coolingEnergyAbsent = false;

        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : capturesByRoom.entrySet()) {
            RoomCode code = Objects.requireNonNull(entry.getKey(),
                    "capturesByRoom cannot contain a null room code");
            DatacenterSimulationStepSnapshot step = Objects.requireNonNull(entry.getValue(),
                    "capturesByRoom['" + code.value() + "'] cannot be null");
            DatacenterOperationalSnapshot operational = step.operationalSnapshot();

            idleItPowerWatts.add(reported(code, "idleItPowerWatts", operational.idleItPowerWatts()));
            maxItPowerWatts.add(reported(code, "maxItPowerWatts", operational.maxItPowerWatts()));
            currentItPowerWatts.add(reported(code, "currentItPowerWatts", operational.currentItPowerWatts()));
            consumedItEnergyWh.add(reported(code, "consumedEnergyWh", step.energySnapshot().consumedEnergyWh()));

            double coolingWatts = operational.coolingPowerWatts();
            if (Double.isNaN(coolingWatts)) coolingPowerAbsent = true;
            else knownCoolingPowerWatts.add(reported(code, "coolingPowerWatts", coolingWatts));

            double coolingEnergyWh = operational.consumedCoolingEnergyWh();
            if (Double.isNaN(coolingEnergyWh)) coolingEnergyAbsent = true;
            else knownCoolingEnergyWh.add(reported(code, "consumedCoolingEnergyWh", coolingEnergyWh));
        }

        requireSoundSubtotal(knownCoolingPowerWatts.total(), "coolingPowerWatts");
        requireSoundSubtotal(knownCoolingEnergyWh.total(), "consumedCoolingEnergyWh");
        double itPowerWatts = currentItPowerWatts.total();
        double itEnergyWh = consumedItEnergyWh.total();
        double coolingPowerWatts = coolingPowerAbsent ? Double.NaN : knownCoolingPowerWatts.total();
        double consumedCoolingEnergyWh = coolingEnergyAbsent ? Double.NaN : knownCoolingEnergyWh.total();

        double totalFacilityPowerWatts = itPowerWatts + coolingPowerWatts;
        double pue = itPowerWatts == 0.0
                ? Double.NaN
                : totalFacilityPowerWatts / itPowerWatts;
        double consumedFacilityEnergyWh = itEnergyWh + consumedCoolingEnergyWh;
        double energyPue = itEnergyWh == 0.0
                ? Double.NaN
                : consumedFacilityEnergyWh / itEnergyWh;

        return new SiteElectricalSnapshot(
                idleItPowerWatts.total(),
                maxItPowerWatts.total(),
                itPowerWatts,
                coolingPowerWatts,
                totalFacilityPowerWatts,
                pue,
                itEnergyWh,
                consumedCoolingEnergyWh,
                consumedFacilityEnergyWh,
                energyPue
        );
    }

    /**
     * Returns one room's contribution to a figure every room reports, after checking it.
     *
     * @throws IllegalArgumentException if the room reports an absent, infinite or negative figure
     */
    private static double reported(RoomCode code, String name, double value) {
        if (!Double.isFinite(value) || value < 0.0)
            throw new IllegalArgumentException("room '" + code.value() + "' reports an unusable "
                    + name + ": expected a finite value >= 0, found " + value);
        return value;
    }

    /**
     * Requires the subtotal of the rooms that did report a figure to be sound on its own.
     *
     * <p>This runs whether or not the site figure is about to be published, because a subtotal that
     * overflowed is a broken site and not a missing one. Without this check an absence elsewhere
     * would turn the overflow into {@link Double#NaN} and report it as nothing at all.
     *
     * @throws IllegalArgumentException if the contributions that exist overflowed when added
     */
    private static void requireSoundSubtotal(double subtotal, String name) {
        if (!Double.isFinite(subtotal) || subtotal < 0.0)
            throw new IllegalArgumentException("the " + name + " the rooms did report do not add up to a"
                    + " usable subtotal; an infinity means they overflowed: " + subtotal);
    }
}

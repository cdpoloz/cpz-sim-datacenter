package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a site of one room must publish as its operational aggregate, computed by hand.
 *
 * <p>Everything here is derived from <b>one capture of the traditional reference</b> and from
 * nothing else. {@link DatacenterSiteSnapshot#of}, {@link SiteOperationalSnapshot#of} and the three
 * aggregators under evaluation are never called: an expectation built with the code being evaluated
 * would agree with it by construction and prove nothing.
 *
 * <p>Thermal watts and electrical watts never meet. Cooling <em>power</em> adds
 * {@link CoolingUnitSnapshot#currentElectricalPowerWatts()} of the room units and the same field of
 * the dedicated rack units' equipment. Cooling <em>capacity</em> adds the zones' heat and the racks'
 * {@link RackCoolingUnitThermalSnapshot#actualCoolingPowerWatts()} against their enabled
 * {@link CoolingUnitSnapshot#currentCoolingPowerWatts()}. Each one is added exactly once, so a
 * figure counted twice fails on both groups at once.
 *
 * <h2>Two tiers of comparison</h2>
 * <p>{@link #assertMatches} compares in two tiers. The <b>exact</b> tier holds the figures a site of
 * one room cannot round: a compensated sum of a single value is that value, bit for bit, so the
 * aggregate must equal the room's own published figure with no tolerance at all. The
 * <b>recomputed</b> tier holds what this class added up itself — over racks, zones and units — where
 * a different summation order is equally correct and may differ in the last places; and the two
 * weighted means, which the aggregator multiplies by the online count and divides by it again. Only
 * those get a tolerance, and only for that reason.
 *
 * <p>Iteration order is forced wherever the JDK does not fix one: {@code racks()} is a
 * {@code Map.copyOf}, whose order carries a per-run salt, so racks are summed sorted by location.
 * Lists keep their own order, which is already deterministic.
 *
 * @author CPZ
 */
record SingleRoomAggregateExpectation(
        double idleItPowerWatts,
        double maxItPowerWatts,
        double currentItPowerWatts,
        double coolingPowerWatts,
        double totalFacilityPowerWatts,
        double pue,
        double consumedItEnergyWh,
        double consumedCoolingEnergyWh,
        double consumedFacilityEnergyWh,
        double energyPue,
        long installedServerCount,
        long onlineServerCount,
        long offlineServerCount,
        double averageOnlineServerTemperatureCelsius,
        double totalItUtilization,
        OptionalDouble usedCoolingCapacityWatts,
        OptionalDouble availableCoolingCapacityWatts,
        OptionalDouble coolingCapacityUtilization,
        double roomCoolingElectricalPowerWatts,
        double rackCoolingElectricalPowerWatts,
        double roomAllocatedCoolingCapacityWatts,
        double rackEnabledCoolingCapacityWatts
) {

    /**
     * How far two equally valid summation orders of the same finite values may differ, relatively.
     *
     * <p>A {@code double} sum reorders to within a few units in the last place, about {@code 2e-16}
     * relative. This is {@code 1e-9}, seven orders of magnitude above that and far below any
     * discrepancy a miscounted room, a double-counted unit or a confused magnitude could produce:
     * the smallest of those here is the rack's electrical contribution, 1000 W against a 6000 W
     * total, which is sixteen percent. It is the same tolerance the MS05d and MS05e suites justify.
     */
    static final double SUMMATION_TOLERANCE = 1.0e-9;

    /** Computes, by hand, what the aggregate of a one-room site must say about this capture. */
    static SingleRoomAggregateExpectation of(DatacenterSimulationStepSnapshot reference) {
        Objects.requireNonNull(reference, "reference cannot be null");
        DatacenterOperationalSnapshot room = reference.operationalSnapshot();

        long installed = 0L;
        long online = 0L;
        double idle = 0.0;
        double max = 0.0;
        double current = 0.0;
        for (RackOperationalSnapshot rack : orderedRacks(room.racks())) {
            installed += rack.installedServerCount();
            online += rack.onlineServerCount();
            idle += rack.idlePowerWatts();
            max += rack.maxPowerWatts();
            current += rack.currentPowerWatts();
        }

        // Electrical watts of the cooling equipment, each unit counted once.
        Optional<CoolingSnapshot> roomCooling = room.roomCoolingSnapshot();
        Optional<RackCoolingSnapshot> rackCooling = room.rackCoolingSnapshot();
        double roomElectricalWatts = sum(roomCooling.map(CoolingSnapshot::units).orElseGet(List::of),
                CoolingUnitSnapshot::currentElectricalPowerWatts);
        double rackElectricalWatts = sum(rackCooling.map(RackCoolingSnapshot::units).orElseGet(List::of),
                unit -> unit.equipment().currentElectricalPowerWatts());
        boolean hasCooling = roomCooling.isPresent() || rackCooling.isPresent();
        double coolingPowerWatts = hasCooling ? roomElectricalWatts + rackElectricalWatts : Double.NaN;
        double totalFacilityPowerWatts = current + coolingPowerWatts;
        double pue = current == 0.0 ? Double.NaN : totalFacilityPowerWatts / current;

        // Accumulated energy in watt-hours, never integrated from this tick's watts or joules.
        double consumedItEnergyWh = reference.energySnapshot().consumedEnergyWh();
        double consumedCoolingEnergyWh = room.facilityEnergySnapshot()
                .map(facility -> facility.consumedRoomCoolingEnergyWh()
                        + facility.consumedRackCoolingEnergyWh())
                .orElse(Double.NaN);
        double consumedFacilityEnergyWh = consumedItEnergyWh + consumedCoolingEnergyWh;
        double energyPue = consumedItEnergyWh == 0.0
                ? Double.NaN
                : consumedFacilityEnergyWh / consumedItEnergyWh;

        // Thermal capacity, from the zones and the dedicated units, never from the electrical side.
        double zonesUsedWatts = sum(roomCooling.map(CoolingSnapshot::zones).orElseGet(List::of),
                CoolingZoneSnapshot::usedCoolingCapacityWatts);
        double zonesAllocatedWatts = sum(roomCooling.map(CoolingSnapshot::zones).orElseGet(List::of),
                CoolingZoneSnapshot::availableCoolingCapacityWatts);
        double racksUsedWatts = sum(rackCooling.map(RackCoolingSnapshot::units).orElseGet(List::of),
                RackCoolingUnitThermalSnapshot::actualCoolingPowerWatts);
        double racksEnabledWatts = sum(rackCooling.map(RackCoolingSnapshot::units).orElseGet(List::of),
                unit -> unit.equipment().currentCoolingPowerWatts());
        double usedWatts = zonesUsedWatts + racksUsedWatts;
        double availableWatts = zonesAllocatedWatts + racksEnabledWatts;

        return new SingleRoomAggregateExpectation(
                idle, max, current, coolingPowerWatts, totalFacilityPowerWatts, pue,
                consumedItEnergyWh, consumedCoolingEnergyWh, consumedFacilityEnergyWh, energyPue,
                installed, online, installed - online,
                online == 0L ? Double.NaN : room.averageOnlineServerTemperatureCelsius(),
                online == 0L ? Double.NaN : room.totalItUtilization(),
                hasCooling ? OptionalDouble.of(usedWatts) : OptionalDouble.empty(),
                hasCooling ? OptionalDouble.of(availableWatts) : OptionalDouble.empty(),
                hasCooling
                        ? OptionalDouble.of(availableWatts == 0.0 ? 0.0 : usedWatts / availableWatts)
                        : OptionalDouble.empty(),
                roomElectricalWatts, rackElectricalWatts, zonesAllocatedWatts, racksEnabledWatts);
    }

    /**
     * Requires a published aggregate to say exactly this.
     *
     * @param reference the capture this expectation was computed from, for the exact tier
     * @param published the aggregate the site published for the same tick
     * @param where variant, room and tick, for the failure message
     */
    void assertMatches(DatacenterSimulationStepSnapshot reference, SiteOperationalSnapshot published,
            String where) {
        DatacenterOperationalSnapshot room = reference.operationalSnapshot();
        SiteElectricalSnapshot electrical = published.electrical();
        SiteServerSnapshot servers = published.servers();
        SiteCoolingSnapshot cooling = published.cooling();

        // Exact tier: a one-room site adds one value, and a compensated sum of one value is that value.
        assertEquals(room.idleItPowerWatts(), electrical.idleItPowerWatts(), where + " idle IT W");
        assertEquals(room.maxItPowerWatts(), electrical.maxItPowerWatts(), where + " max IT W");
        assertEquals(room.currentItPowerWatts(), electrical.currentItPowerWatts(), where + " current IT W");
        assertEquals(room.coolingPowerWatts(), electrical.coolingPowerWatts(), where + " cooling W");
        assertEquals(reference.energySnapshot().consumedEnergyWh(), electrical.consumedItEnergyWh(),
                where + " IT Wh");
        assertEquals(room.consumedCoolingEnergyWh(), electrical.consumedCoolingEnergyWh(),
                where + " cooling Wh");
        assertInternallyCoherent(electrical, where);

        // Recomputed tier: summed here in a fixed order, so only the order may differ.
        assertClose(idleItPowerWatts, electrical.idleItPowerWatts(), where + " idle IT W (racks)");
        assertClose(maxItPowerWatts, electrical.maxItPowerWatts(), where + " max IT W (racks)");
        assertClose(currentItPowerWatts, electrical.currentItPowerWatts(), where + " current IT W (racks)");
        assertClose(coolingPowerWatts, electrical.coolingPowerWatts(), where + " cooling W (units)");
        assertClose(totalFacilityPowerWatts, electrical.totalFacilityPowerWatts(), where + " total W");
        assertClose(pue, electrical.pue(), where + " PUE");
        assertClose(consumedCoolingEnergyWh, electrical.consumedCoolingEnergyWh(),
                where + " cooling Wh (components)");
        assertClose(consumedFacilityEnergyWh, electrical.consumedFacilityEnergyWh(), where + " facility Wh");
        assertClose(energyPue, electrical.energyPue(), where + " energy PUE");

        assertEquals(installedServerCount, servers.installedServerCount(), where + " installed");
        assertEquals(onlineServerCount, servers.onlineServerCount(), where + " online");
        assertEquals(offlineServerCount, servers.offlineServerCount(), where + " offline");
        assertEquals(installedServerCount - onlineServerCount, servers.offlineServerCount(),
                where + " offline = installed - online");
        assertEquals(onlineServerCount > 0L, servers.hasOnlineServers(), where + " hasOnlineServers");
        assertClose(averageOnlineServerTemperatureCelsius,
                servers.averageOnlineServerTemperatureCelsius(), where + " average online temperature");
        assertClose(totalItUtilization, servers.totalItUtilization(), where + " total IT utilization");

        assertEquals(usedCoolingCapacityWatts.isPresent(), cooling.hasCapacity(), where + " has capacity");
        assertClose(usedCoolingCapacityWatts, cooling.usedCoolingCapacityWatts(), where + " used capacity W");
        assertClose(availableCoolingCapacityWatts, cooling.availableCoolingCapacityWatts(),
                where + " available capacity W");
        assertClose(coolingCapacityUtilization, cooling.coolingCapacityUtilization(),
                where + " capacity utilization");

        // The local percentage of the room, contrasted rather than reused.
        assertEquals(room.globalCoolingCapacityUtilization().isPresent(),
                cooling.coolingCapacityUtilization().isPresent(), where + " local capacity presence");
        if (room.globalCoolingCapacityUtilization().isPresent())
            assertClose(room.globalCoolingCapacityUtilization().orElseThrow(),
                    cooling.coolingCapacityUtilization().orElseThrow(), where + " local vs site fraction");
    }

    /**
     * Requires the published electricity to hold together on its own terms.
     *
     * <p>The total is the IT draw plus the cooling draw, and each ratio is its total over its own
     * base — or absent, when that base is zero or the cooling side is unknown. Stated here, on the
     * published values alone, so a failure names the relation rather than a number.
     */
    static void assertInternallyCoherent(SiteElectricalSnapshot electrical, String where) {
        assertEquals(electrical.currentItPowerWatts() + electrical.coolingPowerWatts(),
                electrical.totalFacilityPowerWatts(), where + " total W = IT W + cooling W");
        if (electrical.currentItPowerWatts() == 0.0)
            assertTrue(Double.isNaN(electrical.pue()), where + " PUE must be absent when IT draws nothing");
        else
            assertEquals(electrical.totalFacilityPowerWatts() / electrical.currentItPowerWatts(),
                    electrical.pue(), where + " PUE = total W / IT W");

        assertEquals(electrical.consumedItEnergyWh() + electrical.consumedCoolingEnergyWh(),
                electrical.consumedFacilityEnergyWh(), where + " facility Wh = IT Wh + cooling Wh");
        if (electrical.consumedItEnergyWh() == 0.0)
            assertTrue(Double.isNaN(electrical.energyPue()),
                    where + " energy PUE must be absent when no IT energy has been consumed");
        else
            assertEquals(electrical.consumedFacilityEnergyWh() / electrical.consumedItEnergyWh(),
                    electrical.energyPue(), where + " energy PUE = facility Wh / IT Wh");
    }

    /** Returns whether the dedicated rack cooling contributes to both electricity and capacity. */
    boolean hasDedicatedRackCooling() {
        return rackCoolingElectricalPowerWatts > 0.0 && rackEnabledCoolingCapacityWatts > 0.0;
    }

    /** Returns whether the room units contribute to both electricity and capacity. */
    boolean hasActiveRoomCooling() {
        return roomCoolingElectricalPowerWatts > 0.0 && roomAllocatedCoolingCapacityWatts > 0.0;
    }

    /** Requires the aggregate to be the single count, which rules out counting a part twice. */
    void assertCountsEachContributionOnce(SiteOperationalSnapshot published, String where) {
        SiteElectricalSnapshot electrical = published.electrical();
        SiteCoolingSnapshot cooling = published.cooling();

        assertClose(roomCoolingElectricalPowerWatts + rackCoolingElectricalPowerWatts,
                electrical.coolingPowerWatts(), where + " cooling W counted once");
        assertClose(OptionalDouble.of(roomAllocatedCoolingCapacityWatts + rackEnabledCoolingCapacityWatts),
                cooling.availableCoolingCapacityWatts(), where + " available capacity W counted once");

        // Counting either part twice would land somewhere else entirely.
        if (rackCoolingElectricalPowerWatts > 0.0)
            assertFalse(isClose(roomCoolingElectricalPowerWatts + 2.0 * rackCoolingElectricalPowerWatts,
                    electrical.coolingPowerWatts()), where + " rack electricity counted twice");
        if (rackEnabledCoolingCapacityWatts > 0.0)
            assertFalse(isClose(roomAllocatedCoolingCapacityWatts + 2.0 * rackEnabledCoolingCapacityWatts,
                    cooling.availableCoolingCapacityWatts().orElseThrow()),
                    where + " rack capacity counted twice");
        if (roomCoolingElectricalPowerWatts > 0.0)
            assertFalse(isClose(2.0 * roomCoolingElectricalPowerWatts + rackCoolingElectricalPowerWatts,
                    electrical.coolingPowerWatts()), where + " room electricity counted twice");
        if (roomAllocatedCoolingCapacityWatts > 0.0)
            assertFalse(isClose(2.0 * roomAllocatedCoolingCapacityWatts + rackEnabledCoolingCapacityWatts,
                    cooling.availableCoolingCapacityWatts().orElseThrow()),
                    where + " room capacity counted twice");
    }

    // Comparison primitives

    /** Requires two figures to agree, treating an absence as an absence and never as a zero. */
    static void assertClose(double expected, double actual, String where) {
        assertEquals(Double.isNaN(expected), Double.isNaN(actual),
                where + ": an absence and a value are not the same answer; expected " + expected
                        + ", found " + actual);
        if (Double.isNaN(expected)) return;
        assertTrue(isClose(expected, actual),
                where + ": expected " + expected + ", found " + actual + " (relative tolerance "
                        + SUMMATION_TOLERANCE + ")");
    }

    /** Requires two optional figures to agree, presence included. */
    static void assertClose(OptionalDouble expected, OptionalDouble actual, String where) {
        assertEquals(expected.isPresent(), actual.isPresent(), where + " presence");
        if (expected.isEmpty()) return;
        assertClose(expected.orElseThrow(), actual.orElseThrow(), where);
    }

    /**
     * Returns whether two finite figures agree to within the summation tolerance.
     *
     * <p>Both operands are required to be finite <b>before</b> any arithmetic happens, and not merely
     * to be numbers. An infinity would otherwise carry through the comparison and come out as an
     * agreement: {@code |INF - 42|} is {@code INF}, the threshold {@code 1e-9 * max(1, INF)} is also
     * {@code INF}, and {@code INF <= INF} holds, so an infinite expected value would accept any finite
     * figure at all. The accident is one-sided — with the finite figure as the expected one the
     * threshold stays finite and the comparison refuses — which is exactly why it could sit unnoticed
     * behind a green suite.
     *
     * <p>Refusing is the right answer rather than a conservative one: no room publishes an infinity,
     * the aggregators reject one as an overflow, and an absence is a {@code NaN} that
     * {@link #assertClose(double, double, String)} handles as an absence before it ever gets here.
     */
    static boolean isClose(double expected, double actual) {
        if (!Double.isFinite(expected) || !Double.isFinite(actual)) return false;
        double difference = Math.abs(expected - actual);
        return difference <= SUMMATION_TOLERANCE * Math.max(1.0, Math.abs(expected));
    }

    /** Returns the racks of a capture in a fixed order, since {@code Map.copyOf} salts its own. */
    private static List<RackOperationalSnapshot> orderedRacks(
            Map<RackLocation, RackOperationalSnapshot> racks) {
        return racks.entrySet().stream()
                .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                .map(Map.Entry::getValue)
                .toList();
    }

    /** Adds the values of a list in its own order, with plain addition. */
    private static <T> double sum(List<T> values, java.util.function.ToDoubleFunction<T> reader) {
        double total = 0.0;
        for (T value : values) total += reader.applyAsDouble(value);
        return total;
    }
}

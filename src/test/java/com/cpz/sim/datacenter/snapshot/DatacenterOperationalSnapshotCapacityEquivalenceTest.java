package com.cpz.sim.datacenter.snapshot;

import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A bit-exact characterization of {@link DatacenterOperationalSnapshot#globalCoolingCapacityUtilization()}.
 *
 * <p>This test asserts nothing about what the calculation <em>ought</em> to do. It records what it
 * does today, down to the bit pattern of every result and the text of every refusal, so that the
 * shared extraction MS05d.3 calls for can be proved to change nothing at all. Run before the
 * extraction it pins the behaviour; run after it, an identical trace is the proof of equivalence,
 * and any difference is the extraction having altered something.
 *
 * <p>The comparison is on raw bits rather than on a tolerance on purpose. The calculation sums with
 * {@link java.util.stream.DoubleStream#sum()}, which is compensated summation and does not in
 * general give the same {@code double} as adding the same values with {@code +} in the same order.
 * An extraction that quietly replaced one with the other would still pass any reasonable tolerance,
 * and would still be a change in behaviour.
 *
 * @author CPZ
 */
class DatacenterOperationalSnapshotCapacityEquivalenceTest {

    private static final RackLocation RACK_LOCATION = new RackLocation("C01", new RackCode("R01"));
    private static final long TICK = 1L;
    private static final double ELAPSED_SECONDS = 60.0;

    /**
     * The recorded behaviour of the calculation over the whole battery of captures below.
     *
     * <p>Produced by this very test and pasted back in. It is data, not a derivation: no line of it
     * was computed by hand, because the point is to record what the code does and not what it
     * should do.
     */
    private static final String RECORDED_TRACE = """
            no captures at all = empty
            room only, 400k of 500k = 0.8 [bits=0x3fe999999999999a]
            rack only, 10k of 50k = 0.2 [bits=0x3fc999999999999a]
            room and rack, 410k of 550k = 0.7454545454545455 [bits=0x3fe7dac37dac37db]
            room with a known zero on both sides = 0.0 [bits=0x0]
            rack with its equipment disabled = 0.0 [bits=0x0]
            rack enabled but extracting nothing = 0.0 [bits=0x0]
            room allocated just inside the weight tolerance = 1.0 [bits=0x3ff0000000000000]
            room allocated just outside the weight tolerance ! IllegalStateException: room zone allocation exceeds enabled room cooling capacity or is non-finite
            room with several zones = 0.6 [bits=0x3fe3333333333333]
            rack with several units = 0.25 [bits=0x3fd0000000000000]
            """;

    @Test
    void shouldKeepTheRecordedBehaviourOfTheCapacityCalculation() {
        StringBuilder trace = new StringBuilder();

        trace.append(record("no captures at all",
                snapshot(Optional.empty(), Optional.empty())));

        trace.append(record("room only, 400k of 500k",
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.empty())));

        trace.append(record("rack only, 10k of 50k",
                snapshot(Optional.empty(),
                        Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0))))));

        trace.append(record("room and rack, 410k of 550k",
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0))))));

        trace.append(record("room with a known zero on both sides",
                snapshot(Optional.of(room(zone("Z1", 0.0, 0.0), unit("S1", true, 0.0))),
                        Optional.empty())));

        trace.append(record("rack with its equipment disabled",
                snapshot(Optional.empty(),
                        Optional.of(rack(rackUnit("K1", false, 0.0, 0.0))))));

        trace.append(record("rack enabled but extracting nothing",
                snapshot(Optional.empty(),
                        Optional.of(rack(rackUnit("K1", true, 40_000.0, 0.0))))));

        // The room model accepts influence weights summing to one within a relative tolerance of
        // 1e-9, so an allocation of 100000 W tolerates 1e-4 W of excess and no more.
        trace.append(record("room allocated just inside the weight tolerance",
                snapshot(Optional.of(room(zone("Z1", 100_000.00005, 100_000.00005),
                                unit("S1", true, 100_000.0))),
                        Optional.empty())));

        trace.append(record("room allocated just outside the weight tolerance",
                snapshot(Optional.of(room(zone("Z1", 100_000.0002, 100_000.0002),
                                unit("S1", true, 100_000.0))),
                        Optional.empty())));

        trace.append(record("room with several zones",
                snapshot(Optional.of(new CoolingSnapshot(TICK,
                                List.of(unit("S1", true, 600_000.0), unit("S2", true, 400_000.0)),
                                List.of(zone("Z1", 200_000.0, 600_000.0), zone("Z2", 400_000.0, 400_000.0)))),
                        Optional.empty())));

        RackLocation firstRack = new RackLocation("C01", new RackCode("R01"));
        RackLocation secondRack = new RackLocation("C01", new RackCode("R02"));
        trace.append(record("rack with several units",
                snapshot(Optional.empty(), Optional.of(new RackCoolingSnapshot(TICK, ELAPSED_SECONDS,
                        List.of(rackUnitAt("K1", firstRack, true, 40_000.0, 10_000.0),
                                rackUnitAt("K2", secondRack, true, 40_000.0, 10_000.0)))))));

        assertEquals(RECORDED_TRACE, trace.toString());
    }

    @Test
    void shouldStillRefuseTotalsThatContradictThemselves() {
        // A zone cannot report using more than it has available, so the refusal that guards the
        // site-wide total is pinned where it can be built: on the totals the calculation computes.
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> zone("Z1", 600_000.0, 500_000.0))
                .getMessage().startsWith("usedCoolingCapacityWatts must not exceed"));

        // And a rack unit cannot extract more than its enabled nominal capacity.
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> rackUnit("K1", true, 10_000.0, 50_000.0))
                .getMessage().startsWith("actual rack cooling exceeds enabled nominal capacity"));
    }

    @Test
    void shouldReadNeitherElectricalPowerNorHeatRejection() {
        // Every capture in the battery above draws zero electrical power, so no trace line could
        // have come from electricity. This states that outright for the combined case.
        DatacenterOperationalSnapshot both =
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0)))).get();

        assertEquals(0.0, both.coolingPowerWatts());
        assertEquals(0.0, both.roomCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        assertEquals(0.0, both.rackCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        assertEquals(410_000.0 / 550_000.0, both.globalCoolingCapacityUtilization().orElseThrow());
    }

    // ------------------------------------------------ the extracted public pair

    @Test
    void shouldPublishBothThermalTotalsAndNotJustTheirQuotient() {
        DatacenterOperationalSnapshot both =
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0)))).get();

        DatacenterOperationalSnapshot.CoolingCapacityTotals totals =
                both.coolingCapacityTotals().orElseThrow();

        assertEquals(410_000.0, totals.usedWatts());
        assertEquals(550_000.0, totals.availableWatts());
        assertEquals(410_000.0 / 550_000.0, totals.utilization());
    }

    @Test
    void shouldLeaveTheRatioAgreeingWithTheTotalsBitForBitOverTheWholeBattery() {
        List<Supplier<DatacenterOperationalSnapshot>> battery = List.of(
                snapshot(Optional.empty(), Optional.empty()),
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.empty()),
                snapshot(Optional.empty(), Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0)))),
                snapshot(Optional.of(room(zone("Z1", 400_000.0, 500_000.0), unit("S1", true, 500_000.0))),
                        Optional.of(rack(rackUnit("K1", true, 50_000.0, 10_000.0)))),
                snapshot(Optional.of(room(zone("Z1", 0.0, 0.0), unit("S1", true, 0.0))), Optional.empty()),
                snapshot(Optional.empty(), Optional.of(rack(rackUnit("K1", false, 0.0, 0.0)))),
                snapshot(Optional.of(new CoolingSnapshot(TICK,
                                List.of(unit("S1", true, 600_000.0), unit("S2", true, 400_000.0)),
                                List.of(zone("Z1", 200_000.0, 600_000.0), zone("Z2", 400_000.0, 400_000.0)))),
                        Optional.empty()));

        for (Supplier<DatacenterOperationalSnapshot> capture : battery) {
            DatacenterOperationalSnapshot snapshot = capture.get();
            OptionalDouble ratio = snapshot.globalCoolingCapacityUtilization();
            Optional<DatacenterOperationalSnapshot.CoolingCapacityTotals> totals =
                    snapshot.coolingCapacityTotals();

            assertEquals(totals.isPresent(), ratio.isPresent(),
                    "the ratio is present exactly when the totals are");
            if (totals.isEmpty()) continue;
            assertEquals(Double.doubleToRawLongBits(totals.orElseThrow().utilization()),
                    Double.doubleToRawLongBits(ratio.orElseThrow()),
                    "the delegating ratio is the totals' own quotient, bit for bit");
        }
    }

    @Test
    void shouldHaveNoTotalsOnlyWhenBothCapturesAreAbsent() {
        assertTrue(snapshot(Optional.empty(), Optional.empty()).get().coolingCapacityTotals().isEmpty());
        // Only a room, or only racks, is a valid capture and does publish totals.
        assertTrue(snapshot(Optional.of(room(zone("Z1", 1.0, 2.0), unit("S1", true, 2.0))),
                Optional.empty()).get().coolingCapacityTotals().isPresent());
        assertTrue(snapshot(Optional.empty(), Optional.of(rack(rackUnit("K1", true, 2.0, 1.0))))
                .get().coolingCapacityTotals().isPresent());
    }

    @Test
    void shouldPublishAKnownZeroAsTotalsRatherThanAsAnAbsence() {
        DatacenterOperationalSnapshot.CoolingCapacityTotals totals =
                snapshot(Optional.of(room(zone("Z1", 0.0, 0.0), unit("S1", true, 0.0))), Optional.empty())
                        .get().coolingCapacityTotals().orElseThrow();

        assertEquals(0.0, totals.usedWatts());
        assertEquals(0.0, totals.availableWatts());
        assertEquals(0.0, totals.utilization(), "zero available capacity is a ratio of zero, not a gap");
    }

    @Test
    void shouldRefuseAPairOfTotalsThatCouldNotHaveComeFromACapture() {
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> new DatacenterOperationalSnapshot.CoolingCapacityTotals(Double.NaN, 1.0))
                .getMessage().startsWith("cooling capacity totals must be finite"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> new DatacenterOperationalSnapshot.CoolingCapacityTotals(
                                1.0, Double.POSITIVE_INFINITY))
                .getMessage().startsWith("cooling capacity totals must be finite"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> new DatacenterOperationalSnapshot.CoolingCapacityTotals(-1.0, 1.0))
                .getMessage().startsWith("usedWatts must not be negative"));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> new DatacenterOperationalSnapshot.CoolingCapacityTotals(2.0, 1.0))
                .getMessage().startsWith("usedWatts must not exceed availableWatts"));
        // Both ends of the legitimate range are accepted.
        assertEquals(0.0, new DatacenterOperationalSnapshot.CoolingCapacityTotals(0.0, 0.0).utilization());
        assertEquals(1.0, new DatacenterOperationalSnapshot.CoolingCapacityTotals(5.0, 5.0).utilization());
    }

    // ------------------------------------------------------------------ trace

    /** Records one result, or one refusal, in a form that two runs can be compared character by character. */
    private static String record(String name, Supplier<DatacenterOperationalSnapshot> capture) {
        try {
            OptionalDouble value = capture.get().globalCoolingCapacityUtilization();
            if (value.isEmpty()) return name + " = empty\n";
            double result = value.orElseThrow();
            return name + " = " + result + " [bits=0x"
                    + Long.toHexString(Double.doubleToRawLongBits(result)) + "]\n";
        } catch (RuntimeException refusal) {
            return name + " ! " + refusal.getClass().getSimpleName() + ": " + refusal.getMessage() + "\n";
        }
    }

    // --------------------------------------------------------------- fixtures

    /**
     * An operational capture carrying the given cooling captures and nothing that could distract.
     *
     * <p>Returned as a {@link Supplier} so that a capture whose own construction is refused is
     * recorded by {@link #record} just like a refusal of the calculation itself.
     */
    private static Supplier<DatacenterOperationalSnapshot> snapshot(
            Optional<CoolingSnapshot> roomCooling, Optional<RackCoolingSnapshot> rackCooling) {
        return () -> new DatacenterOperationalSnapshot(
                TICK,
                ELAPSED_SECONDS,
                racksOf(rackCooling),
                Map.of(),
                Map.of(),
                24.0,
                Optional.empty(),
                Double.NaN,
                Double.NaN,
                0.0,
                0.0,
                0.0,
                roomCooling.isEmpty() && rackCooling.isEmpty() ? Double.NaN : 0.0,
                roomCooling.isEmpty() && rackCooling.isEmpty() ? Double.NaN : 0.0,
                Double.NaN,
                rackCooling.isEmpty()
                        ? Optional.empty()
                        : Optional.of(new RoomAirTemperatureSnapshot(TICK, ELAPSED_SECONDS, 24.0)),
                rackCooling,
                Optional.empty(),
                roomCooling
        );
    }

    private static CoolingSnapshot room(CoolingZoneSnapshot zone, CoolingUnitSnapshot unit) {
        return new CoolingSnapshot(TICK, List.of(unit), List.of(zone));
    }

    private static RackCoolingSnapshot rack(RackCoolingUnitThermalSnapshot unit) {
        return new RackCoolingSnapshot(TICK, ELAPSED_SECONDS, List.of(unit));
    }

    /** A zone that uses {@code used} of the {@code available} allocated to it, drawing no power. */
    private static CoolingZoneSnapshot zone(String code, double used, double available) {
        return new CoolingZoneSnapshot(code, used, available, used, 0.0, 2.0, 2.0, 18.0, 28.0, 0.0);
    }

    /** A supply unit with nominal cooling capacity and no electrical power of its own. */
    private static CoolingUnitSnapshot unit(String code, boolean enabled, double nominalCoolingWatts) {
        return new CoolingUnitSnapshot(code, CoolingUnitType.SUPPLY, enabled,
                enabled ? 2.0 : 0.0, 0.0, nominalCoolingWatts, 0.0);
    }

    private static RackCoolingUnitThermalSnapshot rackUnit(String code, boolean enabled,
            double nominalCoolingWatts, double actualCoolingWatts) {
        return rackUnitAt(code, RACK_LOCATION, enabled, nominalCoolingWatts, actualCoolingWatts);
    }

    /** A dedicated rack unit that removes heat and consumes no electricity, so joules stay out of it. */
    private static RackCoolingUnitThermalSnapshot rackUnitAt(String code, RackLocation location,
            boolean enabled, double nominalCoolingWatts, double actualCoolingWatts) {
        double removedJoules = actualCoolingWatts * ELAPSED_SECONDS;
        return new RackCoolingUnitThermalSnapshot(
                new CoolingUnitSnapshot(code, CoolingUnitType.RACK, enabled,
                        enabled ? 1.0 : 0.0, 0.0, nominalCoolingWatts, 0.0),
                location,
                HeatRejectionDestination.ROOM,
                24.0,
                actualCoolingWatts,
                0.0,
                0.0,
                removedJoules,
                removedJoules,
                0.0,
                removedJoules,
                0.0
        );
    }

    /** One empty rack per location a rack cooling unit sits in, which the capture requires to exist. */
    private static Map<RackLocation, RackOperationalSnapshot> racksOf(Optional<RackCoolingSnapshot> rackCooling) {
        if (rackCooling.isEmpty()) return Map.of();
        Map<RackLocation, RackOperationalSnapshot> racks = new java.util.LinkedHashMap<>();
        for (RackCoolingUnitThermalSnapshot unit : rackCooling.orElseThrow().units())
            racks.put(unit.rackLocation(), emptyRack(unit.rackLocation()));
        return racks;
    }

    private static RackOperationalSnapshot emptyRack(RackLocation location) {
        return new RackOperationalSnapshot(location, 0, 0, 0.0, 0.0, 0.0, Double.NaN, 24.0, Double.NaN);
    }
}

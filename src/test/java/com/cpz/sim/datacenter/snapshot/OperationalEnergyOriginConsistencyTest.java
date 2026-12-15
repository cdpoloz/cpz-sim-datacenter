package com.cpz.sim.datacenter.snapshot;

import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that the electrical power of every available cooling capture agrees
 * with the facility field of its own origin.
 *
 * <p>Matching the aggregate is not enough: a room capture of 400 W and a rack
 * capture of 100 W must not be published next to a facility breakdown of 100 W
 * and 400 W, even though both add up to 500 W.</p>
 *
 * <p>Absence is not zero. A capture that is not present states nothing about its
 * origin, so no comparison is made for it.</p>
 *
 * @author CPZ
 */
class OperationalEnergyOriginConsistencyTest {

    private static final long TICK_INDEX = 10L;
    private static final double ELAPSED_SECONDS = 600.0;
    private static final RackLocation RACK_LOCATION = new RackLocation("C01", new RackCode("R01"));

    private static final double IT_POWER_WATTS = 640.0;
    private static final double ROOM_POWER_WATTS = 400.0;
    private static final double RACK_POWER_WATTS = 100.0;
    private static final double COOLING_POWER_WATTS = ROOM_POWER_WATTS + RACK_POWER_WATTS;

    // ------------------------------------------------------- the regression

    @Test
    void rejectsASwappedRoomAndRackBreakdownThatStillAddsUpToTheSameTotal() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.of(rackCooling(RACK_POWER_WATTS)),
                        Optional.of(facility(RACK_POWER_WATTS, ROOM_POWER_WATTS)), COOLING_POWER_WATTS));
        assertTrue(failure.getMessage().contains("room") || failure.getMessage().contains("rack"),
                "the failure must name the discrepant origin: " + failure.getMessage());
    }

    @Test
    void acceptsTheSameSnapshotOnceEachOriginMatchesItsOwnCapture() {
        DatacenterOperationalSnapshot accepted = assertDoesNotThrow(
                () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.of(rackCooling(RACK_POWER_WATTS)),
                        Optional.of(facility(ROOM_POWER_WATTS, RACK_POWER_WATTS)), COOLING_POWER_WATTS));
        assertEquals(COOLING_POWER_WATTS, accepted.coolingPowerWatts());
        assertEquals(IT_POWER_WATTS + COOLING_POWER_WATTS, accepted.totalFacilityPowerWatts());
        assertEquals((IT_POWER_WATTS + COOLING_POWER_WATTS) / IT_POWER_WATTS, accepted.pue());
        assertEquals(TICK_INDEX, accepted.tickIndex());
        assertEquals(ELAPSED_SECONDS, accepted.elapsedSeconds());
    }

    @Test
    void confirmsNoOtherValidationCausesTheRejection() {
        // Same tick, elapsed time, IT power, aggregate cooling power, total and PUE in both cases.
        var swapped = facility(RACK_POWER_WATTS, ROOM_POWER_WATTS);
        var matching = facility(ROOM_POWER_WATTS, RACK_POWER_WATTS);
        assertEquals(matching.tickIndex(), swapped.tickIndex());
        assertEquals(matching.elapsedSeconds(), swapped.elapsedSeconds());
        assertEquals(matching.currentItPowerWatts(), swapped.currentItPowerWatts());
        assertEquals(matching.coolingPowerWatts(), swapped.coolingPowerWatts());
        assertEquals(matching.totalFacilityPowerWatts(), swapped.totalFacilityPowerWatts());
        assertEquals(matching.pue(), swapped.pue());
        assertEquals(matching.consumedFacilityEnergyWh(), swapped.consumedFacilityEnergyWh());
        assertDoesNotThrow(() -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)),
                Optional.of(rackCooling(RACK_POWER_WATTS)), Optional.of(matching), COOLING_POWER_WATTS));
        assertThrows(IllegalArgumentException.class, () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)),
                Optional.of(rackCooling(RACK_POWER_WATTS)), Optional.of(swapped), COOLING_POWER_WATTS));
    }

    // ------------------------------------------- one origin at a time

    @Test
    void namesTheRoomWhenOnlyTheRoomBreakdownDisagrees() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.empty(),
                        Optional.of(facility(ROOM_POWER_WATTS + 25.0, 0.0)), ROOM_POWER_WATTS + 25.0));
        assertTrue(failure.getMessage().contains("room"), failure.getMessage());
    }

    @Test
    void namesTheRackWhenOnlyTheRackBreakdownDisagrees() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.empty(), Optional.of(rackCooling(RACK_POWER_WATTS)),
                        Optional.of(facility(0.0, RACK_POWER_WATTS + 25.0)), RACK_POWER_WATTS + 25.0));
        assertTrue(failure.getMessage().contains("rack"), failure.getMessage());
    }

    @Test
    void doesNotReadAnAbsentCaptureAsZeroWatts() {
        // The room capture is missing while facility still reports 400 W of room cooling.
        assertDoesNotThrow(() -> snapshot(Optional.empty(), Optional.of(rackCooling(RACK_POWER_WATTS)),
                Optional.of(facility(ROOM_POWER_WATTS, RACK_POWER_WATTS)), COOLING_POWER_WATTS));
        // The rack capture is missing while facility still reports 100 W of rack cooling.
        assertDoesNotThrow(() -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.empty(),
                Optional.of(facility(ROOM_POWER_WATTS, RACK_POWER_WATTS)), COOLING_POWER_WATTS));
    }

    @Test
    void distinguishesEquipmentDisabledAtZeroWattsFromMissingData() {
        assertDoesNotThrow(() -> snapshot(Optional.of(roomCooling(0.0)), Optional.of(rackCooling(0.0)),
                Optional.of(facility(0.0, 0.0)), 0.0));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.of(roomCooling(0.0)), Optional.of(rackCooling(0.0)),
                        Optional.of(facility(ROOM_POWER_WATTS, 0.0)), ROOM_POWER_WATTS));
        assertTrue(failure.getMessage().contains("room"), failure.getMessage());
    }

    // ---------------------------------------------- without a facility breakdown

    @Test
    void rejectsACaptureSumThatContradictsTheOperationalCoolingTotal() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.of(rackCooling(RACK_POWER_WATTS)),
                        Optional.empty(), COOLING_POWER_WATTS + 50.0));
        assertTrue(failure.getMessage().contains("cooling"), failure.getMessage());
    }

    @Test
    void rejectsASingleCaptureLargerThanTheWholeCoolingTotal() {
        assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.empty(),
                        Optional.empty(), ROOM_POWER_WATTS - 1.0));
        assertThrows(IllegalArgumentException.class,
                () -> snapshot(Optional.empty(), Optional.of(rackCooling(RACK_POWER_WATTS)),
                        Optional.empty(), RACK_POWER_WATTS - 1.0));
    }

    @Test
    void keepsPartialDetailValidWhenItDoesNotContradictTheTotal() {
        // Only the room capture is known; the remaining 100 W may belong to equipment with no capture.
        assertDoesNotThrow(() -> snapshot(Optional.of(roomCooling(ROOM_POWER_WATTS)), Optional.empty(),
                Optional.empty(), COOLING_POWER_WATTS));
        assertDoesNotThrow(() -> snapshot(Optional.empty(), Optional.of(rackCooling(RACK_POWER_WATTS)),
                Optional.empty(), COOLING_POWER_WATTS));
    }

    @Test
    void keepsHistoricalSnapshotsWithoutAnyElectricalDetailValid() {
        assertDoesNotThrow(() -> snapshot(Optional.empty(), Optional.empty(), Optional.empty(), COOLING_POWER_WATTS));
        assertDoesNotThrow(() -> new DatacenterOperationalSnapshot(TICK_INDEX, ELAPSED_SECONDS, racks(), columns(),
                24.0, Optional.of(RACK_LOCATION), 60.0, 0.60, 200.0, 1000.0, IT_POWER_WATTS,
                Double.NaN, Double.NaN, Double.NaN));
    }

    // ------------------------------------------------------------- fixtures

    private static DatacenterOperationalSnapshot snapshot(
            Optional<CoolingSnapshot> roomCooling, Optional<RackCoolingSnapshot> rackCooling,
            Optional<FacilityEnergySnapshot> facility, double coolingPowerWatts) {
        double total = Double.isNaN(coolingPowerWatts) ? Double.NaN : IT_POWER_WATTS + coolingPowerWatts;
        double pue = Double.isNaN(total) ? Double.NaN : total / IT_POWER_WATTS;
        return new DatacenterOperationalSnapshot(TICK_INDEX, ELAPSED_SECONDS, racks(), columns(), Map.of(),
                24.0, Optional.of(RACK_LOCATION), 60.0, 0.60, 200.0, 1000.0, IT_POWER_WATTS,
                coolingPowerWatts, total, pue,
                Optional.of(new RoomAirTemperatureSnapshot(TICK_INDEX, ELAPSED_SECONDS, 24.0)),
                rackCooling, facility, roomCooling);
    }

    private static Map<RackLocation, RackOperationalSnapshot> racks() {
        return Map.of(RACK_LOCATION, new RackOperationalSnapshot(RACK_LOCATION, 2, 2, 200.0, 1000.0,
                IT_POWER_WATTS, 60.0, 60.0, 0.60));
    }

    private static Map<String, ColumnOperationalSnapshot> columns() {
        return Map.of("C01", new ColumnOperationalSnapshot("C01", 2, 2, 200.0, 1000.0, IT_POWER_WATTS, 60.0, 0.60));
    }

    /** Room capture whose single supply unit consumes the requested electrical power. */
    private static CoolingSnapshot roomCooling(double electricalPowerWatts) {
        boolean enabled = electricalPowerWatts > 0.0;
        return new CoolingSnapshot(TICK_INDEX,
                List.of(new CoolingUnitSnapshot("ROOM-SUP", CoolingUnitType.SUPPLY, enabled,
                        enabled ? 1.0 : 0.0, electricalPowerWatts, enabled ? 1000.0 : 0.0, 400.0)),
                List.of(new CoolingZoneSnapshot("Z1", 0.0, enabled ? 1000.0 : 0.0, 0.0, 0.0,
                        enabled ? 1.0 : 0.0, 0.0, 24.0, 24.0, 0.5)));
    }

    /** Rack capture whose single unit consumes the requested electrical power. */
    private static RackCoolingSnapshot rackCooling(double electricalPowerWatts) {
        boolean enabled = electricalPowerWatts > 0.0;
        CoolingUnitSnapshot equipment = new CoolingUnitSnapshot("RACK-01", CoolingUnitType.RACK, enabled,
                enabled ? 0.4 : 0.0, electricalPowerWatts, enabled ? 2500.0 : 0.0, 100.0);
        double electricalEnergyJoules = electricalPowerWatts * ELAPSED_SECONDS;
        return new RackCoolingSnapshot(TICK_INDEX, ELAPSED_SECONDS,
                List.of(new RackCoolingUnitThermalSnapshot(equipment, RACK_LOCATION,
                        HeatRejectionDestination.EXTERNAL, 24.0, 0.0, 0.0,
                        electricalEnergyJoules, 0.0, electricalEnergyJoules, 0.0, 0.0, 0.0)));
    }

    private static FacilityEnergySnapshot facility(double roomPowerWatts, double rackPowerWatts) {
        return new FacilityEnergySnapshot(TICK_INDEX, ELAPSED_SECONDS,
                IT_POWER_WATTS * ELAPSED_SECONDS / 3600.0,
                roomPowerWatts * ELAPSED_SECONDS / 3600.0,
                rackPowerWatts * ELAPSED_SECONDS / 3600.0,
                IT_POWER_WATTS, roomPowerWatts, rackPowerWatts);
    }
}

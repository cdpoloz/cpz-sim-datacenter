package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.cooling.CoolingConfiguration;
import com.cpz.sim.datacenter.cooling.CoolingSystemOptions;
import com.cpz.sim.datacenter.cooling.CoolingTickInput;
import com.cpz.sim.datacenter.cooling.CoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.cooling.CoolingZoneDefinition;
import com.cpz.sim.datacenter.cooling.CoolingZoneInfluence;
import com.cpz.sim.datacenter.cooling.ExhaustCoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.ServerHeatLoad;
import com.cpz.sim.datacenter.cooling.SupplyCoolingUnitDefinition;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.temperature.RoomAirCoolingPath;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a room cooling capture is self-contained: once taken, nothing it
 * publishes depends on the mutable equipment state any more.
 *
 * <p>Capture A is taken first, both a supply and an exhaust unit are then
 * switched, and only afterwards is A projected. Capture B follows with the same
 * loads and the same temperature. A must still describe the equipment of its own
 * instant while B reflects the commands.</p>
 *
 * <p>Every expectation is recomputed here from the immutable definitions and the
 * documented airflow, recirculation and removal model, so no assertion is a
 * restatement of the production path builders.</p>
 *
 * @author CPZ
 */
class CoolingSystemRoomCaptureTest {

    private static final double AIR_DENSITY = 1.204;
    private static final double AIR_SPECIFIC_HEAT = 1005.0;
    private static final double MAXIMUM_RECIRCULATION = 0.95;
    private static final double RESIDUAL_RECIRCULATION = 0.1;
    private static final double INITIAL_INLET_TEMPERATURE = 24.0;
    private static final double TOLERANCE = 1.0e-9;

    private static final double PROJECTION_TEMPERATURE_CELSIUS = 30.0;
    private static final long TICK_INDEX = 7L;

    private static final ServerLocation FIRST_ZONE_SERVER = new ServerLocation("C01", "R01", "S01");
    private static final ServerLocation SECOND_ZONE_SERVER = new ServerLocation("C02", "R02", "S01");
    private static final double FIRST_ZONE_LOAD_WATTS = 20_000.0;
    private static final double SECOND_ZONE_LOAD_WATTS = 8_000.0;

    private static final Map<String, Boolean> BEFORE_COMMANDS =
            Map.of("SUP1", true, "SUP2", false, "EXH1", true, "EXH2", false);
    private static final Map<String, Boolean> AFTER_COMMANDS =
            Map.of("SUP1", false, "SUP2", true, "EXH1", false, "EXH2", true);

    @Test
    void keepsACaptureSelfContainedWhileLaterCommandsOnlyReachTheNextCapture() {
        CoolingSystem system = new CoolingSystem(configuration());
        CoolingTickInput input = input();

        RoomCoolingTickCapture captureA = system.captureCoupledRoomCooling();

        system.setEnabled("SUP1", false);
        system.setEnabled("SUP2", true);
        system.setEnabled("EXH1", false);
        system.setEnabled("EXH2", true);

        CoolingSnapshot projectionA = system.snapshotForMixedRoom(captureA, input, PROJECTION_TEMPERATURE_CELSIUS);
        RoomCoolingTickCapture captureB = system.captureCoupledRoomCooling();
        CoolingSnapshot projectionB = system.snapshotForMixedRoom(captureB, input, PROJECTION_TEMPERATURE_CELSIUS);

        assertCaptureMatches(captureA, BEFORE_COMMANDS, "capture A");
        assertProjectionMatches(projectionA, BEFORE_COMMANDS, "projection A");
        assertCaptureMatches(captureB, AFTER_COMMANDS, "capture B");
        assertProjectionMatches(projectionB, AFTER_COMMANDS, "projection B");

        assertEquals(projectionA, system.snapshotForMixedRoom(captureA, input, PROJECTION_TEMPERATURE_CELSIUS),
                "projecting the same capture again must repeat its own results");
        assertEquals(AFTER_COMMANDS.get("SUP2"), system.isEnabled("SUP2"),
                "the live system must keep the commanded state");
    }

    @Test
    void makesEveryObservedDimensionDifferBetweenTheTwoCaptures() {
        CoolingSystem system = new CoolingSystem(configuration());
        CoolingTickInput input = input();
        RoomCoolingTickCapture captureA = system.captureCoupledRoomCooling();
        system.setEnabled("SUP1", false);
        system.setEnabled("SUP2", true);
        system.setEnabled("EXH1", false);
        system.setEnabled("EXH2", true);
        RoomCoolingTickCapture captureB = system.captureCoupledRoomCooling();
        CoolingSnapshot projectionA = system.snapshotForMixedRoom(captureA, input, PROJECTION_TEMPERATURE_CELSIUS);
        CoolingSnapshot projectionB = system.snapshotForMixedRoom(captureB, input, PROJECTION_TEMPERATURE_CELSIUS);

        assertNotEquals(captureA.unitSnapshots(), captureB.unitSnapshots(), "operational states must differ");
        assertNotEquals(captureA.totalElectricalPowerWatts(), captureB.totalElectricalPowerWatts(),
                "electrical power must differ");
        for (String zoneCode : List.of("Z1", "Z2")) {
            CoolingZoneSnapshot first = projectionA.findZone(zoneCode).orElseThrow();
            CoolingZoneSnapshot second = projectionB.findZone(zoneCode).orElseThrow();
            assertNotEquals(first.recirculationFraction(), second.recirculationFraction(),
                    zoneCode + ": recirculation must differ");
            assertNotEquals(first.exhaustAirflowCubicMetersPerSecond(), second.exhaustAirflowCubicMetersPerSecond(),
                    zoneCode + ": extraction airflow must differ");
            assertNotEquals(first.availableCoolingCapacityWatts(), second.availableCoolingCapacityWatts(),
                    zoneCode + ": available capacity must differ");
            assertNotEquals(first.usedCoolingCapacityWatts(), second.usedCoolingCapacityWatts(),
                    zoneCode + ": removal must differ");
        }
        assertNotEquals(projectionA.findZone("Z1").orElseThrow().supplyAirflowCubicMetersPerSecond(),
                projectionB.findZone("Z1").orElseThrow().supplyAirflowCubicMetersPerSecond());
        assertTrue(projectionA.findZone("Z1").orElseThrow().usedCoolingCapacityWatts()
                        < projectionA.findZone("Z1").orElseThrow().availableCoolingCapacityWatts(),
                "A limits the first zone by airflow");
        assertEquals(projectionB.findZone("Z1").orElseThrow().availableCoolingCapacityWatts(),
                projectionB.findZone("Z1").orElseThrow().usedCoolingCapacityWatts(), TOLERANCE,
                "B limits the first zone by capacity");
        assertEquals(0.0, projectionB.findZone("Z2").orElseThrow().usedCoolingCapacityWatts(),
                "B leaves the second zone without supply");
    }

    // --------------------------------------------------------- expectations

    private static void assertCaptureMatches(RoomCoolingTickCapture capture, Map<String, Boolean> enabled, String label) {
        List<CoolingUnitDefinition> units = configuration().units();
        assertEquals(units.size(), capture.unitSnapshots().size(), label);
        double expectedElectricalPower = 0.0;
        for (int index = 0; index < units.size(); index++) {
            CoolingUnitDefinition definition = units.get(index);
            CoolingUnitSnapshot snapshot = capture.unitSnapshots().get(index);
            boolean expectedEnabled = enabled.get(definition.code());
            assertEquals(definition.code(), snapshot.unitCode(), label + ": configuration order");
            assertEquals(expectedEnabled, snapshot.enabled(), label + ": " + definition.code());
            assertEquals(expectedEnabled ? definition.ratedAirflowCubicMetersPerSecond() : 0.0,
                    snapshot.currentAirflowCubicMetersPerSecond(), label + ": " + definition.code());
            assertEquals(expectedEnabled ? definition.ratedElectricalPowerWatts() : 0.0,
                    snapshot.currentElectricalPowerWatts(), label + ": " + definition.code());
            assertEquals(expectedEnabled && definition instanceof SupplyCoolingUnitDefinition supply
                    ? supply.ratedCoolingCapacityWatts() : 0.0, snapshot.currentCoolingPowerWatts(),
                    label + ": " + definition.code());
            if (expectedEnabled) expectedElectricalPower += definition.ratedElectricalPowerWatts();
        }
        assertEquals(expectedElectricalPower, capture.totalElectricalPowerWatts(), TOLERANCE, label + ": power");

        List<RoomAirCoolingPath> expectedPaths = new ArrayList<>();
        assertEquals(configuration().zones().size(), capture.zones().size(), label);
        for (int index = 0; index < capture.zones().size(); index++) {
            RoomCoolingTickCapture.Zone zone = capture.zones().get(index);
            Expectation expectation = expectationFor(configuration().zones().get(index).code(), enabled);
            assertEquals(expectation.zoneCode(), zone.zoneCode(), label + ": zone order");
            assertEquals(expectation.supplyAirflow(), zone.supplyAirflowCubicMetersPerSecond(), TOLERANCE, label);
            assertEquals(expectation.exhaustAirflow(), zone.exhaustAirflowCubicMetersPerSecond(), TOLERANCE, label);
            assertEquals(expectation.availableCapacity(), zone.availableCoolingCapacityWatts(), TOLERANCE, label);
            assertEquals(expectation.recirculation(), zone.recirculationFraction(), TOLERANCE, label);
            assertEquals(expectation.paths().size(), zone.paths().size(), label + ": " + zone.zoneCode());
            for (int path = 0; path < expectation.paths().size(); path++) {
                RoomAirCoolingPath expected = expectation.paths().get(path);
                RoomAirCoolingPath actual = zone.paths().get(path);
                assertEquals(expected.heatTransferWattsPerCelsius(), actual.heatTransferWattsPerCelsius(),
                        TOLERANCE * Math.max(1.0, expected.heatTransferWattsPerCelsius()), label);
                assertEquals(expected.supplyTemperatureCelsius(), actual.supplyTemperatureCelsius(), label);
                assertEquals(expected.capacityWatts(), actual.capacityWatts(),
                        TOLERANCE * Math.max(1.0, expected.capacityWatts()), label);
            }
            assertEquals(expectation.removalWatts(), zone.removedHeatWatts(PROJECTION_TEMPERATURE_CELSIUS),
                    TOLERANCE * Math.max(1.0, expectation.removalWatts()), label + ": " + zone.zoneCode());
            expectedPaths.addAll(expectation.paths());
        }
        assertEquals(expectedPaths.size(), capture.paths().size(), label + ": flattened paths keep the zone order");
    }

    private static void assertProjectionMatches(CoolingSnapshot projection, Map<String, Boolean> enabled, String label) {
        assertEquals(TICK_INDEX, projection.tickIndex(), label);
        double expectedElectricalPower = 0.0;
        for (CoolingUnitDefinition definition : configuration().units()) {
            CoolingUnitSnapshot snapshot = projection.findUnit(definition.code()).orElseThrow();
            assertEquals(enabled.get(definition.code()), snapshot.enabled(), label + ": " + definition.code());
            if (enabled.get(definition.code())) expectedElectricalPower += definition.ratedElectricalPowerWatts();
        }
        assertEquals(expectedElectricalPower, projection.totalElectricalPowerWatts(), TOLERANCE, label + ": power");
        for (CoolingZoneDefinition zone : configuration().zones()) {
            Expectation expectation = expectationFor(zone.code(), enabled);
            CoolingZoneSnapshot published = projection.findZone(zone.code()).orElseThrow();
            double load = zone.code().equals("Z1") ? FIRST_ZONE_LOAD_WATTS : SECOND_ZONE_LOAD_WATTS;
            double scale = Math.max(1.0, expectation.removalWatts());
            assertEquals(load, published.generatedHeatWatts(), label + ": " + zone.code());
            assertEquals(expectation.supplyAirflow(), published.supplyAirflowCubicMetersPerSecond(), TOLERANCE, label);
            assertEquals(expectation.exhaustAirflow(), published.exhaustAirflowCubicMetersPerSecond(), TOLERANCE, label);
            assertEquals(expectation.availableCapacity(), published.availableCoolingCapacityWatts(), TOLERANCE, label);
            assertEquals(expectation.recirculation(), published.recirculationFraction(), TOLERANCE, label);
            assertEquals(expectation.removalWatts(), published.usedCoolingCapacityWatts(), TOLERANCE * scale, label);
            assertEquals(Math.max(0.0, load - expectation.removalWatts()), published.coolingDeficitWatts(),
                    TOLERANCE * scale, label + ": " + zone.code());
            assertEquals(PROJECTION_TEMPERATURE_CELSIUS, published.inletAirTemperatureCelsius(), label);
            assertEquals(PROJECTION_TEMPERATURE_CELSIUS, published.exhaustAirTemperatureCelsius(), label);
            assertTrue(published.usedCoolingCapacityWatts() <= published.availableCoolingCapacityWatts(), label);
        }
    }

    /** Resources, recirculation, paths and removal recomputed from the definitions alone. */
    private record Expectation(String zoneCode, double supplyAirflow, double exhaustAirflow,
                               double availableCapacity, double recirculation,
                               List<RoomAirCoolingPath> paths, double removalWatts) {
    }

    private static Expectation expectationFor(String zoneCode, Map<String, Boolean> enabled) {
        double supplyAirflow = 0.0;
        double exhaustAirflow = 0.0;
        double availableCapacity = 0.0;
        for (CoolingUnitDefinition definition : configuration().units()) {
            if (!enabled.get(definition.code())) continue;
            double weight = weightOf(definition, zoneCode);
            if (weight == 0.0) continue;
            if (definition instanceof SupplyCoolingUnitDefinition supply) {
                supplyAirflow += supply.ratedAirflowCubicMetersPerSecond() * weight;
                availableCapacity += supply.ratedCoolingCapacityWatts() * weight;
            } else {
                exhaustAirflow += definition.ratedAirflowCubicMetersPerSecond() * weight;
            }
        }
        double recirculation = expectedRecirculation(supplyAirflow, exhaustAirflow);
        List<RoomAirCoolingPath> paths = new ArrayList<>();
        double removal = 0.0;
        for (CoolingUnitDefinition definition : configuration().units()) {
            if (!enabled.get(definition.code()) || !(definition instanceof SupplyCoolingUnitDefinition supply)) continue;
            double weight = weightOf(definition, zoneCode);
            if (weight == 0.0) continue;
            double conductance = AIR_DENSITY * AIR_SPECIFIC_HEAT * supply.ratedAirflowCubicMetersPerSecond()
                    * weight * (1.0 - recirculation);
            double capacity = supply.ratedCoolingCapacityWatts() * weight;
            paths.add(new RoomAirCoolingPath(conductance, supply.supplyAirTemperatureCelsius(), capacity));
            if (PROJECTION_TEMPERATURE_CELSIUS > supply.supplyAirTemperatureCelsius())
                removal += Math.min(capacity, conductance
                        * (PROJECTION_TEMPERATURE_CELSIUS - supply.supplyAirTemperatureCelsius()));
        }
        return new Expectation(zoneCode, supplyAirflow, exhaustAirflow, availableCapacity, recirculation, paths, removal);
    }

    private static double expectedRecirculation(double supplyAirflow, double exhaustAirflow) {
        if (supplyAirflow == 0.0 || exhaustAirflow == 0.0) return MAXIMUM_RECIRCULATION;
        double penalty = Math.abs(supplyAirflow - exhaustAirflow) / (supplyAirflow + exhaustAirflow);
        double fraction = RESIDUAL_RECIRCULATION + penalty * (MAXIMUM_RECIRCULATION - RESIDUAL_RECIRCULATION);
        return Math.min(MAXIMUM_RECIRCULATION, Math.max(RESIDUAL_RECIRCULATION, fraction));
    }

    private static double weightOf(CoolingUnitDefinition definition, String zoneCode) {
        return definition.influences().stream().filter(influence -> influence.zoneCode().equals(zoneCode))
                .mapToDouble(CoolingZoneInfluence::weight).findFirst().orElse(0.0);
    }

    // ------------------------------------------------------------- fixtures

    /**
     * Two zones and four units whose influence weights partition the room. The
     * first supply is airflow limited and the second is capacity limited, so a
     * command between captures changes states, power, both airflows, capacity,
     * recirculation and removal at once.
     */
    private static CoolingConfiguration configuration() {
        return new CoolingConfiguration(
                List.of(new CoolingZoneDefinition("Z1", Set.of(FIRST_ZONE_SERVER)),
                        new CoolingZoneDefinition("Z2", Set.of(SECOND_ZONE_SERVER))),
                List.of(new SupplyCoolingUnitDefinition("SUP1", 2.0, 400.0, 1_000_000.0, 18.0, List.of(
                                new CoolingZoneInfluence("Z1", 0.6), new CoolingZoneInfluence("Z2", 0.4)), true),
                        new SupplyCoolingUnitDefinition("SUP2", 1.0, 250.0, 300.0, 12.0, List.of(
                                new CoolingZoneInfluence("Z1", 1.0)), false),
                        new ExhaustCoolingUnitDefinition("EXH1", 1.5, 150.0, List.of(
                                new CoolingZoneInfluence("Z1", 0.5), new CoolingZoneInfluence("Z2", 0.5)), true),
                        new ExhaustCoolingUnitDefinition("EXH2", 0.5, 80.0, List.of(
                                new CoolingZoneInfluence("Z2", 1.0)), false)),
                new CoolingSystemOptions(AIR_DENSITY, AIR_SPECIFIC_HEAT, INITIAL_INLET_TEMPERATURE,
                        MAXIMUM_RECIRCULATION, RESIDUAL_RECIRCULATION, 1000.0, 300.0));
    }

    private static CoolingTickInput input() {
        return new CoolingTickInput(TICK_INDEX, 60.0, List.of(
                new ServerHeatLoad(FIRST_ZONE_SERVER, FIRST_ZONE_LOAD_WATTS),
                new ServerHeatLoad(SECOND_ZONE_SERVER, SECOND_ZONE_LOAD_WATTS)));
    }

    // ----------------------------------------- captured equipment identity

    @Test
    void derivesZoneResourcesAndPathsFromTheCapturedUnitStates() {
        CoolingSystem system = new CoolingSystem(configuration());
        RoomCoolingTickCapture capture = system.captureCoupledRoomCooling();
        Map<String, CoolingUnitSnapshot> byCode = new LinkedHashMap<>();
        for (CoolingUnitSnapshot snapshot : capture.unitSnapshots()) byCode.put(snapshot.unitCode(), snapshot);

        double expectedSupplyAirflow = 0.0;
        double expectedExhaustAirflow = 0.0;
        for (CoolingUnitDefinition definition : configuration().units()) {
            CoolingUnitSnapshot snapshot = byCode.get(definition.code());
            double weight = weightOf(definition, "Z1");
            if (!snapshot.enabled() || weight == 0.0) continue;
            if (snapshot.type() == CoolingUnitType.SUPPLY)
                expectedSupplyAirflow += snapshot.currentAirflowCubicMetersPerSecond() * weight;
            else expectedExhaustAirflow += snapshot.currentAirflowCubicMetersPerSecond() * weight;
        }
        RoomCoolingTickCapture.Zone firstZone = capture.zones().getFirst();
        assertEquals(expectedSupplyAirflow, firstZone.supplyAirflowCubicMetersPerSecond(), TOLERANCE,
                "zone airflow must agree with the captured unit snapshots");
        assertEquals(expectedExhaustAirflow, firstZone.exhaustAirflowCubicMetersPerSecond(), TOLERANCE,
                "zone airflow must agree with the captured unit snapshots");
        int expectedPaths = 0;
        for (CoolingZoneDefinition zone : configuration().zones())
            for (CoolingUnitDefinition definition : configuration().units())
                if (byCode.get(definition.code()).enabled()
                        && byCode.get(definition.code()).type() == CoolingUnitType.SUPPLY
                        && weightOf(definition, zone.code()) != 0.0) expectedPaths++;
        assertEquals(expectedPaths, capture.paths().size(),
                "one path per enabled supply unit influencing each zone");
        assertFalse(byCode.get("SUP2").enabled());
        assertTrue(byCode.get("SUP1").enabled());
    }
}

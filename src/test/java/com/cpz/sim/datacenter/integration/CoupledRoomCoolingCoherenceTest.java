package com.cpz.sim.datacenter.integration;

import com.cpz.sim.datacenter.cooling.CoolingConfiguration;
import com.cpz.sim.datacenter.cooling.CoolingSystemOptions;
import com.cpz.sim.datacenter.cooling.CoolingTickInput;
import com.cpz.sim.datacenter.cooling.CoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.CoolingZoneDefinition;
import com.cpz.sim.datacenter.cooling.CoolingZoneInfluence;
import com.cpz.sim.datacenter.cooling.ExhaustCoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.cooling.RackCoolingConfiguration;
import com.cpz.sim.datacenter.cooling.RackCoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.ServerHeatLoad;
import com.cpz.sim.datacenter.cooling.SupplyCoolingUnitDefinition;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerConfig;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerRole;
import com.cpz.sim.datacenter.model.ServerThermalProperties;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.system.CoolingSystem;
import com.cpz.sim.datacenter.system.CoupledRoomTemperatureSystem;
import com.cpz.sim.datacenter.system.RackCoolingSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.temperature.RoomAirTemperatureOptions;
import com.cpz.sim.datacenter.temperature.SimpleServerTemperatureModel;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * Characterizes the room-cooling contract of the coupled model: the equipment
 * state observed while the tick is solved is the same one that is published,
 * and the published zone extraction is the removal of those same cold-air paths
 * evaluated at the final mixed-air temperature.
 *
 * <p>Expected extraction is recomputed here from the immutable definitions and
 * the documented airflow/recirculation model. It never calls back into the
 * production path builders, so the comparison is not circular.</p>
 *
 * @author CPZ
 */
class CoupledRoomCoolingCoherenceTest {

    private static final double AIR_DENSITY = 1.204;
    private static final double AIR_SPECIFIC_HEAT = 1005.0;
    private static final double MAXIMUM_RECIRCULATION = 0.95;
    private static final double RESIDUAL_RECIRCULATION = 0.1;
    private static final double TOLERANCE = 1.0e-9;

    private static final String[] COLUMNS = {"C01", "C02", "C03"};
    private static final String[] RACK_CODES = {"R01", "R02", "R03"};

    // ------------------------------------------------------------- coherence

    @Test
    void publishesZoneExtractionOfTheSamePathsEvaluatedAtTheFinalMixedAirTemperature() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.cooling.enable("SUP3");
        fixture.cooling.enable("EXH2");
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        for (long index = 1; index <= 4; index++) {
            fixture.advance(index, 60);
            assertProjectionMatchesIndependentReference(fixture);
        }
    }

    @Test
    void publishesCapacityLimitedExtractionWithoutExceedingAvailableCapacity() {
        Fixture fixture = fixture(threeZoneConfiguration(240.0));
        fixture.powerWatts(600.0, 1500.0, 600.0, 1500.0, 600.0, 1500.0);
        for (long index = 1; index <= 3; index++) {
            fixture.advance(index, 60);
            CoolingSnapshot cooling = assertProjectionMatchesIndependentReference(fixture);
            for (CoolingZoneSnapshot zone : cooling.zones()) {
                assertEquals(zone.availableCoolingCapacityWatts(), zone.usedCoolingCapacityWatts(), TOLERANCE,
                        "a saturated zone must report its whole available capacity as used");
                assertTrue(zone.hasCoolingDeficit(), "a saturated zone must report the uncovered load");
            }
        }
    }

    @Test
    void publishesZeroExtractionForZonesWithoutInfluenceAndForUnforcedRooms() {
        Fixture fixture = fixture(singleInfluenceConfiguration());
        fixture.powerWatts(0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        fixture.advance(1, 60);
        CoolingSnapshot cooling = assertProjectionMatchesIndependentReference(fixture);
        assertEquals(0.0, cooling.findZone("Z2").orElseThrow().availableCoolingCapacityWatts());
        assertEquals(0.0, cooling.findZone("Z2").orElseThrow().usedCoolingCapacityWatts());
        assertEquals(0.0, cooling.findZone("Z2").orElseThrow().supplyAirflowCubicMetersPerSecond());
        assertEquals(MAXIMUM_RECIRCULATION, cooling.findZone("Z2").orElseThrow().recirculationFraction());
    }

    @ParameterizedTest
    @CsvSource({
            "true, true, 1000000.0", "true, false, 1000000.0", "false, true, 1000000.0", "false, false, 1000000.0",
            "true, true, 240.0", "true, false, 240.0", "false, true, 240.0", "false, false, 240.0"
    })
    void keepsTheProjectionCoherentAcrossTheSupplyAndExhaustScenarioMatrix(
            boolean supplyEnabled, boolean exhaustEnabled, double capacityWatts) {
        Fixture fixture = fixture(threeZoneConfiguration(capacityWatts));
        fixture.cooling.setEnabled("SUP1", supplyEnabled);
        fixture.cooling.setEnabled("SUP2", supplyEnabled);
        fixture.cooling.setEnabled("EXH1", exhaustEnabled);
        fixture.powerWatts(400.0, 900.0, 400.0, 900.0, 400.0, 900.0);
        for (long index = 1; index <= 3; index++) {
            fixture.advance(index, 60);
            CoolingSnapshot cooling = assertProjectionMatchesIndependentReference(fixture);
            assertEquals(supplyEnabled, cooling.findUnit("SUP1").orElseThrow().enabled());
            assertEquals(exhaustEnabled, cooling.findUnit("EXH1").orElseThrow().enabled());
            if (!supplyEnabled) assertEquals(0.0, cooling.totalCoolingDeficitWatts()
                    - cooling.totalGeneratedHeatWatts(), TOLERANCE);
        }
    }

    @Test
    void reportsNoExtractionWhileEveryRoomUnitIsDisabledAndResumesWhenSupplyReturns() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.cooling.disable("SUP1");
        fixture.cooling.disable("SUP2");
        fixture.cooling.disable("EXH1");
        fixture.powerWatts(400.0, 900.0, 400.0, 900.0, 400.0, 900.0);
        fixture.advance(1, 60);
        CoupledRoomThermalSnapshot silent = fixture.coupled.lastSnapshot().orElseThrow();
        assertEquals(0.0, silent.removedHeatJoules());
        assertEquals(0.0, fixture.coolingSnapshot().totalElectricalPowerWatts());
        for (CoolingZoneSnapshot zone : fixture.coolingSnapshot().zones())
            assertEquals(0.0, zone.usedCoolingCapacityWatts());
        fixture.cooling.enable("SUP1");
        fixture.advance(2, 60);
        assertTrue(fixture.coupled.lastSnapshot().orElseThrow().removedHeatJoules() > 0.0);
        assertProjectionMatchesIndependentReference(fixture);
    }

    // ------------------------------------------------- single capture per tick

    @Test
    void derivesElectricalPowerLoadAndProjectionFromTheSameEquipmentCapture() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        fixture.advance(1, 60);
        CoolingSnapshot cooling = fixture.coolingSnapshot();
        var facility = fixture.coupled.lastSnapshot().orElseThrow().facilityEnergySnapshot().orElseThrow();
        assertEquals(cooling.totalElectricalPowerWatts(), facility.roomCoolingPowerWatts(),
                "the ledger power and the published units must come from one capture");
        assertEquals(cooling.totalGeneratedHeatWatts(), facility.currentItPowerWatts(), TOLERANCE,
                "the projected zone load and the ledger IT power must come from one capture");
        assertEquals(2000.0, facility.currentItPowerWatts(), TOLERANCE);
        assertEquals(900.0, facility.roomCoolingPowerWatts());
        assertEquals(cooling.totalElectricalPowerWatts() * 60.0 / 3600.0,
                facility.consumedRoomCoolingEnergyWh(), TOLERANCE);
    }

    @Test
    void leavesThePublishedProjectionIntactWhenEquipmentChangesAfterTheCaptureAndAppliesItNextTick() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        fixture.advance(1, 60);
        CoolingSnapshot captured = fixture.coolingSnapshot();
        CoupledRoomThermalSnapshot capturedThermal = fixture.coupled.lastSnapshot().orElseThrow();
        double capturedRoom = fixture.coupled.roomAirTemperatureCelsius();

        fixture.cooling.disable("SUP1");
        fixture.cooling.enable("SUP3");
        assertSame(captured, fixture.coolingSnapshot());
        assertSame(capturedThermal, fixture.coupled.lastSnapshot().orElseThrow());
        assertTrue(captured.findUnit("SUP1").orElseThrow().enabled());
        assertFalse(captured.findUnit("SUP3").orElseThrow().enabled());
        assertEquals(capturedRoom, fixture.coupled.roomAirTemperatureCelsius());

        fixture.advance(2, 60);
        CoolingSnapshot next = fixture.coolingSnapshot();
        assertFalse(next.findUnit("SUP1").orElseThrow().enabled());
        assertTrue(next.findUnit("SUP3").orElseThrow().enabled());
        assertNotEquals(captured, next);
        assertTrue(captured.findUnit("SUP1").orElseThrow().enabled(),
                "an already published snapshot must stay immutable");
        assertProjectionMatchesIndependentReference(fixture);
    }

    @Test
    void keepsEarlierSnapshotsAfterFurtherTicksAndClearsOnlyThePublicationOnReset() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        fixture.advance(1, 60);
        CoolingSnapshot first = fixture.coolingSnapshot();
        List<Boolean> firstStates = first.units().stream().map(unit -> unit.enabled()).toList();
        fixture.cooling.disable("SUP2");
        fixture.advance(2, 60);
        assertEquals(firstStates, first.units().stream().map(unit -> unit.enabled()).toList());
        assertNotEquals(first.tickIndex(), fixture.coolingSnapshot().tickIndex());

        fixture.reset();
        assertTrue(fixture.coupled.lastCoolingSnapshot().isEmpty());
        assertTrue(fixture.coupled.lastSnapshot().isEmpty());
        assertEquals(firstStates, first.units().stream().map(unit -> unit.enabled()).toList());
        assertTrue(fixture.cooling.isEnabled("SUP2"), "reset restores the configured equipment state");

        fixture.advance(1, 60);
        CoolingSnapshot replayed = fixture.coolingSnapshot();
        assertEquals(1L, replayed.tickIndex());
        assertEquals(first.units(), replayed.units());
        assertEquals(first.zones(), replayed.zones());
        assertProjectionMatchesIndependentReference(fixture);
    }

    @Test
    void separatesFinalInstantaneousExtractionInWattsFromTheEnergyIntegratedOverSubsteps() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.powerWatts(600.0, 1500.0, 600.0, 1500.0, 600.0, 1500.0);
        fixture.advance(1, 600);
        CoolingSnapshot cooling = fixture.coolingSnapshot();
        CoupledRoomThermalSnapshot thermal = fixture.coupled.lastSnapshot().orElseThrow();
        double finalExtractionWatts = cooling.zones().stream()
                .mapToDouble(CoolingZoneSnapshot::usedCoolingCapacityWatts).sum();
        assertTrue(finalExtractionWatts > 0.0);
        assertTrue(thermal.removedHeatJoules() > 0.0);
        assertNotEquals(thermal.removedHeatJoules(), finalExtractionWatts * 600.0,
                "the ledger must integrate the substeps instead of scaling the final power");
        assertTrue(Math.abs(thermal.removedHeatJoules() - finalExtractionWatts * 600.0)
                > 1.0e-3 * Math.abs(thermal.removedHeatJoules()),
                "a warming room must integrate strictly less energy than its final power suggests");
        assertProjectionMatchesIndependentReference(fixture);
    }

    @Test
    void accumulatesRoomCoolingEnergyPerTickFromTheCapturedElectricalPower() {
        Fixture fixture = fixture(threeZoneConfiguration(1_000_000.0));
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        double expectedWh = 0.0;
        for (long index = 1; index <= 3; index++) {
            if (index == 3) fixture.cooling.disable("SUP1");
            fixture.advance(index, 60);
            var facility = fixture.coupled.lastSnapshot().orElseThrow().facilityEnergySnapshot().orElseThrow();
            expectedWh += facility.roomCoolingPowerWatts() * 60.0 / 3600.0;
            assertEquals(expectedWh, facility.consumedRoomCoolingEnergyWh(), TOLERANCE);
            assertEquals(fixture.coolingSnapshot().totalElectricalPowerWatts(), facility.roomCoolingPowerWatts());
        }
        assertEquals(500.0, fixture.coolingSnapshot().totalElectricalPowerWatts());
    }

    // ----------------------------------------------------------- no equipment

    @Test
    void publishesNoRoomCoolingProjectionWithoutConfiguredEquipment() {
        Datacenter datacenter = datacenter();
        TemperatureSystemOptions options = new TemperatureSystemOptions(24.0, 24.0, 5000.0, 8.0);
        TemperatureSystem temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel());
        CoupledRoomTemperatureSystem coupled = new CoupledRoomTemperatureSystem(datacenter, temperatures, options,
                roomOptions(), Optional.empty());
        datacenter.getServers().forEach(server -> server.setCurrentPowerWatts(200.0));
        coupled.update(new SimulationTick(1, Duration.ofSeconds(60), Duration.ofSeconds(60)));
        assertTrue(coupled.lastCoolingSnapshot().isEmpty());
        assertTrue(coupled.lastSnapshot().orElseThrow().facilityEnergySnapshot().isEmpty());
        assertEquals(0.0, coupled.lastSnapshot().orElseThrow().removedHeatJoules());
    }

    // ------------------------------------------------- rack boundaries

    @ParameterizedTest
    @CsvSource({"ROOM", "EXTERNAL"})
    void keepsTheRoomProjectionCoherentWhileRackUnitsRejectHeatToEitherBoundary(HeatRejectionDestination destination) {
        Datacenter datacenter = datacenter();
        TemperatureSystemOptions options = new TemperatureSystemOptions(24.0, 24.0, 5000.0, 8.0);
        TemperatureSystem temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel());
        CoolingSystem cooling = new CoolingSystem(threeZoneConfiguration(1_000_000.0));
        RackCoolingSystem rackCooling = new RackCoolingSystem(new RackCoolingConfiguration(AIR_DENSITY,
                AIR_SPECIFIC_HEAT, List.of(new RackCoolingUnitDefinition("RC1", new RackLocation("C01", "R01"),
                26.0, 9000.0, 35.0, 0.4, 2500.0, 17.0, 600.0, destination, true))));
        CoupledRoomTemperatureSystem coupled = new CoupledRoomTemperatureSystem(datacenter, temperatures, options,
                roomOptions(), Optional.of(cooling), Optional.of(rackCooling));
        Fixture fixture = new Fixture(datacenter, temperatures, cooling, coupled);
        fixture.powerWatts(300.0, 450.0, 220.0, 980.0, 50.0, 0.0);
        for (long index = 1; index <= 3; index++) {
            fixture.advance(index, 60);
            assertProjectionMatchesIndependentReference(fixture);
            CoupledRoomThermalSnapshot thermal = fixture.coupled.lastSnapshot().orElseThrow();
            assertEquals(0.0, thermal.energyBalanceResidualJoules(), 2.0e-6);
            if (destination == HeatRejectionDestination.ROOM) {
                assertTrue(thermal.rackHeatRejectedToRoomJoules() > 0.0);
                assertEquals(0.0, thermal.rackHeatRejectedExternalJoules());
            } else {
                assertTrue(thermal.rackHeatRejectedExternalJoules() > 0.0);
                assertEquals(0.0, thermal.rackHeatRejectedToRoomJoules());
            }
        }
    }

    // ------------------------------------------------------------ large fleet

    @Test
    void keepsOneCaptureCoherentForALargeFleetAcrossToggledTicks() {
        List<Rack> racks = new ArrayList<>();
        List<Server> servers = new ArrayList<>();
        List<String> slots = List.of("S1", "S2", "S3", "S4", "S5", "S6", "S7", "S8", "S9", "S10");
        ServerConfig model = new ServerConfig("M", "CPZ", "Synthetic", 0.0f, 300.0f,
                new ServerThermalProperties(12000.0, 12.0));
        Set<ServerLocation> even = new LinkedHashSet<>();
        Set<ServerLocation> odd = new LinkedHashSet<>();
        for (int index = 1; index <= 100; index++) {
            String rackCode = "R" + index;
            racks.add(new Rack(new RackCode(rackCode), new RackLocation("C01", rackCode), slots));
            for (String slot : slots) {
                ServerLocation location = new ServerLocation("C01", rackCode, slot);
                Server server = new Server(location, model, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
                server.setCurrentPowerWatts(index % 3 == 0 ? 0.0 : 5.0 + (index % 7));
                servers.add(server);
                (index % 2 == 0 ? even : odd).add(location);
            }
        }
        Datacenter datacenter = new Datacenter(racks, servers);
        TemperatureSystemOptions options = new TemperatureSystemOptions(80.0, 90.0, 12000.0, 12.0);
        TemperatureSystem temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel());
        List<CoolingZoneInfluence> split = List.of(new CoolingZoneInfluence("ZE", 0.55),
                new CoolingZoneInfluence("ZO", 0.45));
        CoolingSystem cooling = new CoolingSystem(new CoolingConfiguration(
                List.of(new CoolingZoneDefinition("ZE", even), new CoolingZoneDefinition("ZO", odd)),
                List.of(new SupplyCoolingUnitDefinition("BIG", 12.0, 5000.0, 40000.0, 18.0, split, true),
                        new ExhaustCoolingUnitDefinition("OUT", 9.0, 2000.0, split, true)), options()));
        CoupledRoomTemperatureSystem coupled = new CoupledRoomTemperatureSystem(datacenter, temperatures, options,
                new RoomAirTemperatureOptions(80.0, 20_000_000.0, 80.0, 0.0), Optional.of(cooling));
        Fixture fixture = new Fixture(datacenter, temperatures, cooling, coupled);
        double maximumResidual = 0.0;
        for (long index = 1; index <= 12; index++) {
            if (index == 5) cooling.disable("BIG");
            if (index == 9) cooling.enable("BIG");
            fixture.advance(index, 60);
            assertProjectionMatchesIndependentReference(fixture);
            CoupledRoomThermalSnapshot thermal = fixture.coupled.lastSnapshot().orElseThrow();
            maximumResidual = Math.max(maximumResidual, Math.abs(thermal.energyBalanceResidualJoules()));
            assertEquals(index >= 5 && index < 9 ? 2000.0 : 7000.0,
                    fixture.coolingSnapshot().totalElectricalPowerWatts());
            assertTrue(Double.isFinite(fixture.coupled.roomAirTemperatureCelsius()));
        }
        assertTrue(maximumResidual < 1.0e-4, "large-fleet energy residual: " + maximumResidual);
    }

    // ------------------------------------- independent-call contract preserved

    @Test
    void keepsUnpartitionedInfluenceWeightsUsableOutsideTheCoupledPathBuilders() {
        ServerLocation location = new ServerLocation("C01", new RackCode("R01"), "S01");
        CoolingConfiguration configuration = new CoolingConfiguration(
                List.of(new CoolingZoneDefinition("Z1", Set.of(location))),
                List.of(new SupplyCoolingUnitDefinition("SUP", 1.0, 400.0, 1000.0, 18.0,
                        List.of(new CoolingZoneInfluence("Z1", 0.5)), true)),
                options());
        CoolingSystem system = new CoolingSystem(configuration);
        CoolingTickInput input = new CoolingTickInput(3L, 60.0, List.of(new ServerHeatLoad(location, 500.0)));
        assertThrows(IllegalArgumentException.class, system::roomAirCoolingPaths);
        assertDoesNotThrow(() -> system.tick(input));
        CoolingSnapshot projection = assertDoesNotThrow(() -> system.snapshotForMixedRoom(input, 30.0));
        CoolingZoneSnapshot zone = projection.findZone("Z1").orElseThrow();
        double expected = AIR_DENSITY * AIR_SPECIFIC_HEAT * 1.0 * 0.5 * (1.0 - MAXIMUM_RECIRCULATION) * (30.0 - 18.0);
        assertEquals(500.0, zone.availableCoolingCapacityWatts(), "half of the rated capacity reaches the zone");
        assertEquals(expected, zone.usedCoolingCapacityWatts(), TOLERANCE * 500.0,
                "half of the rated airflow still limits the removal");
        assertTrue(zone.usedCoolingCapacityWatts() < zone.availableCoolingCapacityWatts());
        assertEquals(400.0, projection.totalElectricalPowerWatts());
    }

    @Test
    void keepsStandaloneCoolingTicksIndependentOfTheMixedRoomProjection() {
        CoolingSystem system = new CoolingSystem(threeZoneConfiguration(1_000_000.0));
        CoolingSystem reference = new CoolingSystem(threeZoneConfiguration(1_000_000.0));
        CoolingTickInput input = new CoolingTickInput(1L, 60.0, heatLoads(500.0));
        system.snapshotForMixedRoom(input, 31.0);
        system.roomAirCoolingPaths();
        system.currentUnitSnapshots();
        assertEquals(reference.tick(input), system.tick(input),
                "read-only projections must not advance the legacy zone state");
    }

    // ----------------------------------------------------------- independent reference

    /**
     * Recomputes airflow, recirculation, available capacity and removal for every
     * zone straight from the immutable definitions, then compares them with the
     * published projection at the final mixed-air temperature.
     *
     * @param fixture scenario holding the last published projection
     * @return the published cooling snapshot that was verified
     */
    private static CoolingSnapshot assertProjectionMatchesIndependentReference(Fixture fixture) {
        CoolingSnapshot cooling = fixture.coolingSnapshot();
        double room = fixture.coupled.roomAirTemperatureCelsius();
        double expectedTotal = 0.0;
        double publishedTotal = 0.0;
        for (CoolingZoneDefinition zone : fixture.cooling.configuration().zones()) {
            CoolingZoneSnapshot published = cooling.findZone(zone.code()).orElseThrow();
            double supplyAirflow = 0.0;
            double exhaustAirflow = 0.0;
            double available = 0.0;
            for (CoolingUnitDefinition unit : fixture.cooling.configuration().units()) {
                if (!fixture.cooling.isEnabled(unit.code())) continue;
                double weight = weightOf(unit, zone.code());
                if (weight == 0.0) continue;
                if (unit instanceof SupplyCoolingUnitDefinition supply) {
                    supplyAirflow += supply.ratedAirflowCubicMetersPerSecond() * weight;
                    available += supply.ratedCoolingCapacityWatts() * weight;
                } else {
                    exhaustAirflow += unit.ratedAirflowCubicMetersPerSecond() * weight;
                }
            }
            double recirculation = expectedRecirculation(supplyAirflow, exhaustAirflow);
            double expected = 0.0;
            for (CoolingUnitDefinition unit : fixture.cooling.configuration().units()) {
                if (!fixture.cooling.isEnabled(unit.code())) continue;
                if (!(unit instanceof SupplyCoolingUnitDefinition supply)) continue;
                double weight = weightOf(unit, zone.code());
                if (weight == 0.0 || room <= supply.supplyAirTemperatureCelsius()) continue;
                double flowLimited = AIR_DENSITY * AIR_SPECIFIC_HEAT * supply.ratedAirflowCubicMetersPerSecond()
                        * weight * (1.0 - recirculation) * (room - supply.supplyAirTemperatureCelsius());
                expected += Math.min(supply.ratedCoolingCapacityWatts() * weight, flowLimited);
            }
            double scale = Math.max(1.0, Math.abs(expected));
            assertEquals(supplyAirflow, published.supplyAirflowCubicMetersPerSecond(), TOLERANCE, zone.code());
            assertEquals(exhaustAirflow, published.exhaustAirflowCubicMetersPerSecond(), TOLERANCE, zone.code());
            assertEquals(available, published.availableCoolingCapacityWatts(), TOLERANCE, zone.code());
            assertEquals(recirculation, published.recirculationFraction(), TOLERANCE, zone.code());
            assertEquals(expected, published.usedCoolingCapacityWatts(), TOLERANCE * scale, zone.code());
            assertEquals(Math.max(0.0, published.generatedHeatWatts() - expected),
                    published.coolingDeficitWatts(), TOLERANCE * scale, zone.code());
            assertEquals(room, published.inletAirTemperatureCelsius(), zone.code());
            assertEquals(room, published.exhaustAirTemperatureCelsius(), zone.code());
            expectedTotal += expected;
            publishedTotal += published.usedCoolingCapacityWatts();
        }
        assertEquals(expectedTotal, publishedTotal, TOLERANCE * Math.max(1.0, Math.abs(expectedTotal)),
                "total published extraction must match the independent reference");
        return cooling;
    }

    private static double expectedRecirculation(double supplyAirflow, double exhaustAirflow) {
        if (supplyAirflow == 0.0 || exhaustAirflow == 0.0) return MAXIMUM_RECIRCULATION;
        double penalty = Math.abs(supplyAirflow - exhaustAirflow) / (supplyAirflow + exhaustAirflow);
        double fraction = RESIDUAL_RECIRCULATION + penalty * (MAXIMUM_RECIRCULATION - RESIDUAL_RECIRCULATION);
        return Math.min(MAXIMUM_RECIRCULATION, Math.max(RESIDUAL_RECIRCULATION, fraction));
    }

    private static double weightOf(CoolingUnitDefinition unit, String zoneCode) {
        return unit.influences().stream().filter(influence -> influence.zoneCode().equals(zoneCode))
                .mapToDouble(CoolingZoneInfluence::weight).findFirst().orElse(0.0);
    }

    // ------------------------------------------------------------- fixtures

    private record Fixture(Datacenter datacenter, TemperatureSystem temperatures,
                           CoolingSystem cooling, CoupledRoomTemperatureSystem coupled, long[] elapsedSeconds) {

        Fixture(Datacenter datacenter, TemperatureSystem temperatures,
                CoolingSystem cooling, CoupledRoomTemperatureSystem coupled) {
            this(datacenter, temperatures, cooling, coupled, new long[1]);
        }

        void powerWatts(double... watts) {
            List<Server> servers = datacenter.getServers();
            for (int i = 0; i < servers.size(); i++) servers.get(i).setCurrentPowerWatts(watts[i % watts.length]);
        }

        void advance(long index, long seconds) {
            elapsedSeconds[0] += seconds;
            coupled.update(new SimulationTick(index, Duration.ofSeconds(elapsedSeconds[0]), Duration.ofSeconds(seconds)));
        }

        void reset() {
            coupled.reset();
            elapsedSeconds[0] = 0L;
        }

        CoolingSnapshot coolingSnapshot() {
            return coupled.lastCoolingSnapshot().orElseThrow();
        }
    }

    private static Fixture fixture(CoolingConfiguration configuration) {
        Datacenter datacenter = datacenter();
        TemperatureSystemOptions options = new TemperatureSystemOptions(24.0, 24.0, 5000.0, 8.0);
        TemperatureSystem temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel());
        CoolingSystem cooling = new CoolingSystem(configuration);
        CoupledRoomTemperatureSystem coupled = new CoupledRoomTemperatureSystem(datacenter, temperatures, options,
                roomOptions(), Optional.of(cooling));
        return new Fixture(datacenter, temperatures, cooling, coupled);
    }

    private static RoomAirTemperatureOptions roomOptions() {
        return new RoomAirTemperatureOptions(30.0, 2_000_000.0, 22.0, 150.0);
    }

    private static CoolingSystemOptions options() {
        return new CoolingSystemOptions(AIR_DENSITY, AIR_SPECIFIC_HEAT, 24.0,
                MAXIMUM_RECIRCULATION, RESIDUAL_RECIRCULATION, 1000.0, 300.0);
    }

    private static Datacenter datacenter() {
        List<Rack> racks = new ArrayList<>();
        List<Server> servers = new ArrayList<>();
        ServerConfig light = new ServerConfig("M01", "CPZ", "Light", 100.0f, 600.0f,
                new ServerThermalProperties(5000.0, 8.0));
        ServerConfig heavy = new ServerConfig("M02", "CPZ", "Heavy", 100.0f, 1500.0f,
                new ServerThermalProperties(20000.0, 16.0));
        for (int index = 0; index < COLUMNS.length; index++) {
            RackLocation location = new RackLocation(COLUMNS[index], RACK_CODES[index]);
            racks.add(new Rack(new RackCode(RACK_CODES[index]), location, List.of("S01", "S02")));
            servers.add(new Server(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S01"), light,
                    HardwareStatus.OK, ServerRole.GENERAL_PURPOSE));
            servers.add(new Server(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S02"), heavy,
                    HardwareStatus.OK, ServerRole.AI));
        }
        return new Datacenter(racks, servers);
    }

    private static List<CoolingZoneDefinition> zones() {
        List<CoolingZoneDefinition> zones = new ArrayList<>();
        for (int index = 0; index < COLUMNS.length; index++) {
            Set<ServerLocation> locations = new LinkedHashSet<>();
            locations.add(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S01"));
            locations.add(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S02"));
            zones.add(new CoolingZoneDefinition("Z" + (index + 1), locations));
        }
        return zones;
    }

    private static List<ServerHeatLoad> heatLoads(double watts) {
        List<ServerHeatLoad> loads = new ArrayList<>();
        for (int index = 0; index < COLUMNS.length; index++) {
            loads.add(new ServerHeatLoad(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S01"), watts));
            loads.add(new ServerHeatLoad(new ServerLocation(COLUMNS[index], RACK_CODES[index], "S02"), watts));
        }
        return loads;
    }

    /** Three zones, split influences, different supply temperatures and sizes. */
    private static CoolingConfiguration threeZoneConfiguration(double largeCapacityWatts) {
        return new CoolingConfiguration(zones(), List.of(
                new SupplyCoolingUnitDefinition("SUP1", 2.0, 400.0, largeCapacityWatts, 18.0, List.of(
                        new CoolingZoneInfluence("Z1", 0.5), new CoolingZoneInfluence("Z2", 0.3),
                        new CoolingZoneInfluence("Z3", 0.2)), true),
                new SupplyCoolingUnitDefinition("SUP2", 1.5, 300.0, 1200.0, 15.0, List.of(
                        new CoolingZoneInfluence("Z2", 0.6), new CoolingZoneInfluence("Z3", 0.4)), true),
                new SupplyCoolingUnitDefinition("SUP3", 0.8, 150.0, 500.0, 21.0, List.of(
                        new CoolingZoneInfluence("Z1", 1.0)), false),
                new ExhaustCoolingUnitDefinition("EXH1", 1.2, 200.0, List.of(
                        new CoolingZoneInfluence("Z1", 0.4), new CoolingZoneInfluence("Z2", 0.4),
                        new CoolingZoneInfluence("Z3", 0.2)), true),
                new ExhaustCoolingUnitDefinition("EXH2", 0.7, 90.0, List.of(
                        new CoolingZoneInfluence("Z3", 1.0)), false)), options());
    }

    /** One supply and one exhaust bound to a single zone; the others see no influence. */
    private static CoolingConfiguration singleInfluenceConfiguration() {
        return new CoolingConfiguration(zones(), List.of(
                new SupplyCoolingUnitDefinition("SUP1", 2.0, 400.0, 3000.0, 18.0,
                        List.of(new CoolingZoneInfluence("Z1", 1.0)), true),
                new ExhaustCoolingUnitDefinition("EXH1", 1.2, 200.0,
                        List.of(new CoolingZoneInfluence("Z3", 1.0)), true)), options());
    }
}

package com.cpz.sim.datacenter.integration;

import com.cpz.sim.datacenter.config.definition.*;
import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.factory.*;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.ServerRole;
import com.cpz.sim.datacenter.snapshot.*;
import com.cpz.sim.datacenter.system.*;
import com.cpz.sim.datacenter.temperature.SimpleServerTemperatureModel;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the electrical ledger through the real pipeline: the provider, the
 * history recorder and the room-cooling attachment all publish an operational
 * view whose cooling power must agree with each origin that reports it.
 *
 * <p>The IT integrator ({@link EnergyConsumptionSystem}) and the facility
 * integrator ({@link CoupledRoomTemperatureSystem}) stay independent here; the
 * test contrasts both routes instead of merging them.</p>
 *
 * @author CPZ
 */
class FacilityEnergyOriginIntegrationTest {

    private static final double IT_ENERGY_TOLERANCE = 1.0e-8;
    private static final double TOLERANCE = 1.0e-9;
    private static final double SERVER_POWER_WATTS = 200.0;
    private static final double ROOM_POWER_WATTS = 600.0;
    private static final double RACK_POWER_WATTS = 500.0;

    // ------------------------------------------------------------- fixture

    private record Fixture(Datacenter datacenter, CoupledRoomTemperatureSystem coupled,
                           EnergyConsumptionSystem energy, ServerHealthSystem health,
                           DatacenterOperationalSnapshotProvider operations,
                           EnergyConsumptionSnapshotProvider energyProvider,
                           TemperatureSnapshotProvider temperatures, HealthSnapshotProvider healthProvider,
                           DatacenterSimulationHistoryRecorder recorder, CoolingSystem roomSystem,
                           long[] elapsedSeconds) {

        SimulationTick advance(long index, long seconds) {
            elapsedSeconds[0] += seconds;
            var tick = new SimulationTick(index, Duration.ofSeconds(elapsedSeconds[0]), Duration.ofSeconds(seconds));
            coupled.update(tick);
            health.update(tick);
            energy.update(tick);
            return tick;
        }

        DatacenterSimulationStepSnapshot record(long index, long seconds) {
            return recorder.record(advance(index, seconds));
        }

        void resetAll() {
            coupled.reset();
            energy.reset();
            recorder.clear();
            elapsedSeconds[0] = 0L;
        }

        void powerWatts(double watts) {
            datacenter.getServers().forEach(server -> server.setCurrentPowerWatts(watts));
        }
    }

    private static Fixture fixture(boolean roomCooling, boolean rackCooling) {
        var influences = List.of(new CoolingZoneInfluenceConfigDefinition("Z1", 0.25),
                new CoolingZoneInfluenceConfigDefinition("Z2", 0.75));
        var rackUnits = new ArrayList<RackCoolingUnitConfigDefinition>();
        if (rackCooling) rackUnits.add(new RackCoolingUnitConfigDefinition("RC1", "C01", "R01", 30, 10000, 40,
                0.1, 2000, 18, RACK_POWER_WATTS, HeatRejectionDestination.ROOM, true));
        var definition = new DatacenterDefinition("Facility energy origins", new DatacenterLayoutDefinition(List.of(
                new RackDefinition("R01", "C01", "R01", List.of("S01")),
                new RackDefinition("R01", "C02", "R01", List.of("S01")))),
                List.of(new ServerModelDefinition("M", "CPZ", "Test", 100, 300)),
                List.of(new ServerDefinition("C01", "R01", "S01", "M", "OK", ServerRole.GENERAL_PURPOSE),
                        new ServerDefinition("C02", "R01", "S01", "M", "OK", ServerRole.GENERAL_PURPOSE)),
                new TemperatureSystemOptionsDefinition(24, 24, 5000, 8), null,
                roomCooling ? new CoolingConfigDefinition(
                        List.of(new CoolingZoneConfigDefinition("Z1", List.of("C01"), List.of("R01")),
                                new CoolingZoneConfigDefinition("Z2", List.of("C02"), List.of("R01"))),
                        List.of(new SupplyCoolingUnitConfigDefinition("SUP", 1, 400, 1000, 18, influences, true)),
                        List.of(new ExhaustCoolingUnitConfigDefinition("EXH", 1, 200, influences, true)),
                        new CoolingSystemOptionsDefinition(1.204, 1005, 24, 0.95, 0.1, 1000, 300)) : null,
                null, null, null, new RoomAirTemperatureOptionsDefinition(24, 2000000, 24, 0),
                rackUnits.isEmpty() ? null : new RackCoolingConfigDefinition(1.204, 1005, rackUnits));
        var datacenter = new DatacenterFactory().create(definition);
        datacenter.getServers().forEach(server -> server.setCurrentPowerWatts(SERVER_POWER_WATTS));
        TemperatureSystemOptions options = new TemperatureSystemOptionsFactory().create(definition);
        var temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel());
        var room = new CoolingConfigurationFactory().create(definition, datacenter).map(CoolingSystem::new);
        var coupled = new CoupledRoomTemperatureSystemFactory().create(definition, datacenter, temperatures, room).orElseThrow();
        var energy = new EnergyConsumptionSystem(datacenter);
        var health = new ServerHealthSystem(datacenter, temperatures, ServerHealthOptions.defaults());
        var energyProvider = new EnergyConsumptionSnapshotProvider(datacenter, energy);
        var temperatureProvider = new TemperatureSnapshotProvider(datacenter, temperatures, options);
        var healthProvider = new HealthSnapshotProvider(datacenter, health, temperatures);
        var operations = new DatacenterOperationalSnapshotProvider(datacenter);
        var recorder = new DatacenterSimulationHistoryRecorder(energyProvider, temperatureProvider, healthProvider,
                operations, coupled::lastCoolingSnapshot, new DatacenterSimulationHistory(), Optional.empty(),
                coupled::lastSnapshot);
        return new Fixture(datacenter, coupled, energy, health, operations, energyProvider,
                temperatureProvider, healthProvider, recorder, room.orElse(null), new long[1]);
    }

    // ------------------------------------------- provider and history attach

    @Test
    void rejectsASwappedBreakdownBuiltThroughTheProviderInputs() {
        var fixture = fixture(true, true);
        var tick = fixture.advance(1, 60);
        var thermal = fixture.coupled.lastSnapshot().orElseThrow();
        var room = fixture.coupled.lastCoolingSnapshot().orElseThrow();
        var facility = thermal.facilityEnergySnapshot().orElseThrow();
        assertEquals(ROOM_POWER_WATTS, room.totalElectricalPowerWatts());
        assertEquals(RACK_POWER_WATTS, thermal.rackCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());

        var swapped = new FacilityEnergySnapshot(facility.tickIndex(), facility.elapsedSeconds(),
                facility.consumedItEnergyWh(), facility.consumedRoomCoolingEnergyWh(),
                facility.consumedRackCoolingEnergyWh(), facility.currentItPowerWatts(),
                facility.rackCoolingPowerWatts(), facility.roomCoolingPowerWatts());
        assertEquals(facility.coolingPowerWatts(), swapped.coolingPowerWatts());
        assertEquals(facility.totalFacilityPowerWatts(), swapped.totalFacilityPowerWatts());

        var energySnapshot = fixture.energyProvider.snapshot(tick);
        var temperatureSnapshot = fixture.temperatures.snapshot(tick);
        var healthSnapshot = fixture.healthProvider.snapshot(tick);
        assertDoesNotThrow(() -> fixture.operations.snapshot(energySnapshot, temperatureSnapshot, healthSnapshot,
                Optional.of(room), Optional.of(thermal.roomAir()), thermal.rackCoolingSnapshot(), Optional.of(facility)));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> fixture.operations.snapshot(energySnapshot, temperatureSnapshot, healthSnapshot,
                        Optional.of(room), Optional.of(thermal.roomAir()), thermal.rackCoolingSnapshot(),
                        Optional.of(swapped)));
        assertTrue(failure.getMessage().contains("room") || failure.getMessage().contains("rack"), failure.getMessage());
    }

    @Test
    void rejectsAnAttachedRoomCaptureThatContradictsTheRecordedCoolingTotal() {
        var fixture = fixture(true, false);
        var tick = fixture.advance(1, 60);
        var room = fixture.coupled.lastCoolingSnapshot().orElseThrow();
        var operational = fixture.operations.snapshot(fixture.energyProvider.snapshot(tick),
                fixture.temperatures.snapshot(tick), fixture.healthProvider.snapshot(tick), Optional.empty(),
                Optional.of(fixture.coupled.lastSnapshot().orElseThrow().roomAir()), Optional.empty(), Optional.empty());
        assertTrue(Double.isNaN(operational.coolingPowerWatts()), "no capture means no cooling data");
        // A NaN cooling total offers nothing to contrast, so the historical attachment stays valid.
        assertDoesNotThrow(() -> new DatacenterOperationalSnapshot(operational, room));

        var smallerTotal = fixture.operations.snapshot(fixture.energyProvider.snapshot(tick),
                fixture.temperatures.snapshot(tick), fixture.healthProvider.snapshot(tick), Optional.empty(),
                Optional.of(fixture.coupled.lastSnapshot().orElseThrow().roomAir()),
                Optional.of(new RackCoolingSnapshot(tick.index(), tick.elapsedSeconds(),
                        List.of(rackUnitSnapshot(10.0, tick.deltaSeconds())))), Optional.empty());
        assertEquals(10.0, smallerTotal.coolingPowerWatts());
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new DatacenterOperationalSnapshot(smallerTotal, room));
        assertTrue(failure.getMessage().contains("room"), failure.getMessage());
    }

    @Test
    void keepsTheRecordedHistoryConsistentAcrossTheWholePipeline() {
        var fixture = fixture(true, true);
        var step = fixture.record(1, 60);
        var operational = step.operationalSnapshot();
        var facility = step.facilityEnergySnapshot().orElseThrow();
        assertEquals(ROOM_POWER_WATTS, operational.roomCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        assertEquals(ROOM_POWER_WATTS, facility.roomCoolingPowerWatts());
        assertEquals(RACK_POWER_WATTS, operational.rackCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        assertEquals(RACK_POWER_WATTS, facility.rackCoolingPowerWatts());
        assertEquals(ROOM_POWER_WATTS + RACK_POWER_WATTS, operational.coolingPowerWatts());
        assertEquals(2 * SERVER_POWER_WATTS, operational.currentItPowerWatts());
        assertSame(step, fixture.recorder.history().find(1L).orElseThrow());
    }

    // ------------------------------------------------ origin combinations

    @Test
    void publishesRoomOnlyRackOnlyBothAndNoCoolingAccordingToContract() {
        var roomOnly = fixture(true, false).record(1, 60).operationalSnapshot();
        assertEquals(ROOM_POWER_WATTS, roomOnly.coolingPowerWatts());
        assertEquals(ROOM_POWER_WATTS, roomOnly.facilityEnergySnapshot().orElseThrow().roomCoolingPowerWatts());
        assertEquals(0.0, roomOnly.facilityEnergySnapshot().orElseThrow().rackCoolingPowerWatts());
        assertTrue(roomOnly.rackCoolingSnapshot().isEmpty());

        var rackOnly = fixture(false, true).record(1, 60).operationalSnapshot();
        assertEquals(RACK_POWER_WATTS, rackOnly.coolingPowerWatts());
        assertEquals(RACK_POWER_WATTS, rackOnly.facilityEnergySnapshot().orElseThrow().rackCoolingPowerWatts());
        assertEquals(0.0, rackOnly.facilityEnergySnapshot().orElseThrow().roomCoolingPowerWatts());
        assertTrue(rackOnly.roomCoolingSnapshot().isEmpty());

        var both = fixture(true, true).record(1, 60).operationalSnapshot();
        assertEquals(ROOM_POWER_WATTS + RACK_POWER_WATTS, both.coolingPowerWatts());

        var none = fixture(false, false).record(1, 60).operationalSnapshot();
        assertTrue(Double.isNaN(none.coolingPowerWatts()), "no cooling equipment leaves cooling power as NaN");
        assertTrue(Double.isNaN(none.totalFacilityPowerWatts()));
        assertTrue(Double.isNaN(none.pue()));
        assertFalse(none.hasCoolingData());
        assertFalse(none.hasFacilityPowerData());
        assertFalse(none.hasPue());
        assertTrue(none.facilityEnergySnapshot().isEmpty(), "absence of equipment is not a zero-watt ledger");
        assertTrue(Double.isNaN(none.consumedCoolingEnergyWh()));
        assertTrue(Double.isNaN(none.consumedFacilityEnergyWh()));
    }

    @Test
    void reportsZeroWattsForDisabledEquipmentWithoutTurningItIntoMissingData() {
        var fixture = fixture(true, true);
        fixture.roomSystem.configuration().units().forEach(unit -> fixture.roomSystem.disable(unit.code()));
        fixture.coupled.rackCoolingSystem().orElseThrow().disable("RC1");
        var operational = fixture.record(1, 60).operationalSnapshot();
        var facility = operational.facilityEnergySnapshot().orElseThrow();
        assertEquals(0.0, operational.coolingPowerWatts(), "disabled equipment consumes zero watts");
        assertEquals(0.0, facility.roomCoolingPowerWatts());
        assertEquals(0.0, facility.rackCoolingPowerWatts());
        assertTrue(operational.roomCoolingSnapshot().isPresent(), "a disabled unit is still captured");
        assertTrue(operational.rackCoolingSnapshot().isPresent());
        assertTrue(operational.hasCoolingData(), "zero watts is data, not absence");
        assertEquals(2 * SERVER_POWER_WATTS, operational.totalFacilityPowerWatts());
        assertEquals(1.0, operational.pue());
    }

    // ----------------------------------------------------- PUE denominators

    @Test
    void separatesTheInstantaneousAndAccumulatedPueDenominatorsWhenItPowerIsZero() {
        var fixture = fixture(true, true);
        fixture.record(1, 60);
        var warm = fixture.coupled.lastSnapshot().orElseThrow().facilityEnergySnapshot().orElseThrow();
        assertTrue(warm.consumedItEnergyWh() > 0.0);

        fixture.powerWatts(0.0);
        var operational = fixture.record(2, 60).operationalSnapshot();
        var facility = operational.facilityEnergySnapshot().orElseThrow();
        assertEquals(0.0, facility.currentItPowerWatts());
        assertTrue(Double.isNaN(facility.pue()), "the instantaneous denominator is zero at this tick");
        assertTrue(Double.isNaN(operational.pue()));
        assertTrue(facility.consumedItEnergyWh() > 0.0, "previous IT consumption survives in the ledger");
        assertEquals(warm.consumedItEnergyWh(), facility.consumedItEnergyWh(), TOLERANCE);
        assertTrue(Double.isFinite(facility.energyPue()), "the accumulated denominator is still positive");
        assertEquals(facility.consumedFacilityEnergyWh() / facility.consumedItEnergyWh(), facility.energyPue(), TOLERANCE);
        assertTrue(facility.energyPue() > 1.0);
    }

    @Test
    void leavesBothPueDenominatorsUndefinedWhenNoItEnergyHasBeenConsumed() {
        var fixture = fixture(true, true);
        fixture.powerWatts(0.0);
        var operational = fixture.record(1, 60).operationalSnapshot();
        var facility = operational.facilityEnergySnapshot().orElseThrow();
        assertEquals(0.0, facility.currentItPowerWatts());
        assertEquals(0.0, facility.consumedItEnergyWh());
        assertTrue(Double.isNaN(facility.pue()));
        assertTrue(Double.isNaN(facility.energyPue()));
        assertTrue(Double.isNaN(operational.pue()));
        assertEquals(ROOM_POWER_WATTS + RACK_POWER_WATTS, operational.totalFacilityPowerWatts());
    }

    // -------------------------------------- several ticks, reset and replay

    @Test
    void crossChecksBothIntegratorsAcrossTicksCommandsAndResetDeterministically() {
        var fixture = fixture(true, true);
        List<String> firstRun = runScenario(fixture);
        var keptStep = fixture.recorder.history().find(1L).orElseThrow();
        var keptFacility = keptStep.facilityEnergySnapshot().orElseThrow();
        double keptRoomWh = keptFacility.consumedRoomCoolingEnergyWh();

        fixture.resetAll();
        assertTrue(fixture.coupled.lastSnapshot().isEmpty());
        assertEquals(0.0, fixture.energy.getConsumedEnergyWh());
        assertEquals(keptRoomWh, keptStep.facilityEnergySnapshot().orElseThrow().consumedRoomCoolingEnergyWh(),
                "an already published snapshot keeps its values after reset");

        List<String> secondRun = runScenario(fixture);
        assertEquals(firstRun, secondRun, "the same inputs and commands must replay identically after reset");
    }

    /**
     * Runs ticks with different loads, durations and cooling commands, checking
     * each published step against independent references, and returns a trace.
     */
    private static List<String> runScenario(Fixture fixture) {
        List<String> trace = new ArrayList<>();
        double expectedItWh = 0.0;
        double expectedRoomWh = 0.0;
        double expectedRackWh = 0.0;
        double[] loads = {200.0, 150.0, 300.0, 0.0};
        long[] durations = {60L, 30L, 120L, 60L};
        for (int index = 0; index < loads.length; index++) {
            fixture.powerWatts(loads[index]);
            if (index == 2) fixture.roomSystem.disable("EXH");
            if (index == 3) fixture.coupled.rackCoolingSystem().orElseThrow().disable("RC1");
            long seconds = durations[index];
            var step = fixture.record(index + 1L, seconds);
            var operational = step.operationalSnapshot();
            var facility = step.facilityEnergySnapshot().orElseThrow();
            var thermal = step.coupledThermalSnapshot().orElseThrow();

            double expectedItWatts = 2.0 * loads[index];
            double expectedRoomWatts = index >= 2 ? ROOM_POWER_WATTS - 200.0 : ROOM_POWER_WATTS;
            double expectedRackWatts = index >= 3 ? 0.0 : RACK_POWER_WATTS;
            expectedItWh += expectedItWatts * seconds / 3600.0;
            expectedRoomWh += expectedRoomWatts * seconds / 3600.0;
            expectedRackWh += expectedRackWatts * seconds / 3600.0;

            // Instantaneous electrical power, in watts, per origin.
            assertEquals(expectedItWatts, operational.currentItPowerWatts(), TOLERANCE);
            assertEquals(expectedRoomWatts, facility.roomCoolingPowerWatts(), TOLERANCE);
            assertEquals(expectedRackWatts, facility.rackCoolingPowerWatts(), TOLERANCE);
            assertEquals(expectedRoomWatts + expectedRackWatts, operational.coolingPowerWatts(), TOLERANCE);
            assertEquals(expectedItWatts + expectedRoomWatts + expectedRackWatts,
                    operational.totalFacilityPowerWatts(), TOLERANCE);

            // Accumulated electrical energy, in watt-hours, against an independent integral.
            assertEquals(expectedRoomWh, facility.consumedRoomCoolingEnergyWh(), TOLERANCE);
            assertEquals(expectedRackWh, facility.consumedRackCoolingEnergyWh(), TOLERANCE);
            assertEquals(expectedRoomWh + expectedRackWh, facility.consumedCoolingEnergyWh(), TOLERANCE);
            assertEquals(expectedItWh, facility.consumedItEnergyWh(), TOLERANCE);
            assertEquals(expectedItWh + expectedRoomWh + expectedRackWh, facility.consumedFacilityEnergyWh(), TOLERANCE);

            // The two independent integrators must agree on IT energy within the existing tolerance.
            double routeDifference = Math.abs(facility.consumedItEnergyWh() - step.energySnapshot().consumedEnergyWh());
            assertTrue(routeDifference <= IT_ENERGY_TOLERANCE + 1.0e-9 * Math.max(facility.consumedItEnergyWh(),
                    step.energySnapshot().consumedEnergyWh()), "IT energy routes diverged by " + routeDifference + " Wh");

            // Both PUE readings against independent references.
            if (expectedItWatts == 0.0) assertTrue(Double.isNaN(operational.pue()));
            else assertEquals((expectedItWatts + expectedRoomWatts + expectedRackWatts) / expectedItWatts,
                    operational.pue(), TOLERANCE);
            assertEquals((expectedItWh + expectedRoomWh + expectedRackWh) / expectedItWh, facility.energyPue(), TOLERANCE);

            // Thermal joules are a different magnitude and must not be read as electricity.
            assertNotEquals(thermal.removedHeatJoules(), facility.consumedCoolingEnergyWh());
            assertTrue(thermal.inputElectricalEnergyJoules() >= 0.0);
            assertEquals(expectedItWatts * seconds, thermal.inputElectricalEnergyJoules(), 1.0e-6);

            trace.add(String.format("%d|%s|%s|%s|%s|%s", step.tickIndex(),
                    Double.toHexString(operational.currentItPowerWatts()),
                    Double.toHexString(operational.coolingPowerWatts()),
                    Double.toHexString(facility.consumedItEnergyWh()),
                    Double.toHexString(facility.consumedRoomCoolingEnergyWh()),
                    Double.toHexString(facility.consumedRackCoolingEnergyWh())));
        }
        return trace;
    }

    // ------------------------------------------------------------- helpers

    private static RackCoolingUnitThermalSnapshot rackUnitSnapshot(double electricalPowerWatts, double seconds) {
        var equipment = new CoolingUnitSnapshot("RC-EXTRA", CoolingUnitType.RACK, true, 0.1,
                electricalPowerWatts, 2000.0, electricalPowerWatts);
        double electricalEnergyJoules = electricalPowerWatts * seconds;
        return new RackCoolingUnitThermalSnapshot(equipment,
                new com.cpz.sim.datacenter.model.RackLocation("C01", "R01"), HeatRejectionDestination.EXTERNAL,
                24.0, 0.0, 0.0, electricalEnergyJoules, 0.0, electricalEnergyJoules, 0.0, 0.0, 0.0);
    }
}

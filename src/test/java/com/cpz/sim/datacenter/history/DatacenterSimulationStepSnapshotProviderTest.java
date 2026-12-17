package com.cpz.sim.datacenter.history;

import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Capturing one finished step without any history in sight.
 *
 * <p>These tests exercise {@link DatacenterSimulationStepSnapshotProvider} on its own: no
 * {@link DatacenterSimulationHistory}, no {@link HotAisleTemperatureHistoryRecorder} and no
 * {@link DatacenterSimulationHistoryRecorder} is built anywhere in them, which is the point of
 * extracting the capture. They also check that capturing never advances the simulation and never
 * reuses an earlier read.</p>
 *
 * @author CPZ
 */
class DatacenterSimulationStepSnapshotProviderTest {

    @TempDir
    Path directory;

    @Test
    void shouldCaptureACompletedStepWithoutAnyHistory() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationStepSnapshotProvider provider = provider(scenario);

        DatacenterSimulationStepSnapshot step = provider.capture(scenario.step()).stepSnapshot();

        assertEquals(1L, step.tickIndex());
        assertEquals(60.0, step.elapsedSeconds());
        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.hasRackCoolingSnapshot());
        assertEquals(Optional.of(scenario.composition().coolingSnapshot().orElseThrow()), step.coolingSnapshot());
        assertEquals(scenario.composition().coupledThermalSnapshot(), step.coupledThermalSnapshot());
        CoupledRoomThermalSnapshot thermal = step.coupledThermalSnapshot().orElseThrow();
        assertEquals(Optional.of(thermal.roomAir()), step.operationalSnapshot().roomAirSnapshot());
        assertEquals(thermal.rackCoolingSnapshot(), step.rackCoolingSnapshot());
        assertEquals(thermal.facilityEnergySnapshot(), step.facilityEnergySnapshot());
    }

    @Test
    void shouldNotAdvanceTheSimulationWhileCapturing() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationStepSnapshotProvider provider = provider(scenario);
        SimulationTick tick = scenario.step();
        SimulationTick beforeCapture = scenario.currentTick();

        provider.capture(tick);
        provider.capture(tick);

        assertEquals(beforeCapture, scenario.currentTick());
        assertEquals(1L, scenario.currentTick().index());
    }

    @Test
    void shouldReadEverythingAgainOnEveryCapture() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationStepSnapshotProvider provider = provider(scenario);
        SimulationTick first = scenario.step();
        DatacenterSimulationStepSnapshot captured = provider.capture(first).stepSnapshot();
        String dumpOfFirst = StepSnapshotDump.of(captured);

        DatacenterSimulationStepSnapshot again = provider.capture(scenario.currentTick()).stepSnapshot();
        assertEquals(dumpOfFirst, StepSnapshotDump.of(again));

        DatacenterSimulationStepSnapshot afterAnotherStep = provider.capture(scenario.step()).stepSnapshot();

        assertNotEquals(dumpOfFirst, StepSnapshotDump.of(afterAnotherStep));
        assertEquals(2L, afterAnotherStep.tickIndex());
        assertEquals(dumpOfFirst, StepSnapshotDump.of(captured));
    }

    @Test
    void shouldReturnTheOperationalSnapshotTheStepCarries() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationStepSnapshotProvider.Capture capture = provider(scenario).capture(scenario.step());

        assertSame(capture.stepSnapshot().operationalSnapshot(), capture.operationalSnapshot());
    }

    @Test
    void shouldValidateTheTickBeforeReachingAnyProvider() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationStepSnapshotProvider provider = provider(scenario);

        assertEquals("tick must not be null",
                assertThrows(NullPointerException.class, () -> provider.capture(null)).getMessage());
    }

    @Test
    void shouldValidateItsArgumentsInTheOrderTheRecorderAlwaysUsed() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);

        assertEquals("coupledThermalSnapshotSupplier must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(null, null, null, null, null, null)).getMessage());
        assertEquals("energySnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(null, null, null, null, null, Optional::empty))
                .getMessage());
        assertEquals("temperatureSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(scenario.energyProvider(), null, null, null, null,
                        Optional::empty)).getMessage());
        assertEquals("healthSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(scenario.energyProvider(),
                        scenario.temperatureProvider(), null, null, null, Optional::empty)).getMessage());
        assertEquals("operationalSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), null, null, Optional::empty))
                .getMessage());
        assertEquals("coolingSnapshotSupplier must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationStepSnapshotProvider(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), scenario.operationalProvider(),
                        null, Optional::empty)).getMessage());
    }

    @Test
    void shouldDistinguishAnEmptyCaptureFromANullOne() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        SimulationTick tick = scenario.step();

        DatacenterSimulationStepSnapshotProvider empty = new DatacenterSimulationStepSnapshotProvider(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), Optional::empty, Optional::empty);
        DatacenterSimulationStepSnapshot step = empty.capture(tick).stepSnapshot();
        assertTrue(step.coolingSnapshot().isEmpty());
        assertTrue(step.coupledThermalSnapshot().isEmpty());

        DatacenterSimulationStepSnapshotProvider nullCooling = new DatacenterSimulationStepSnapshotProvider(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), () -> null, scenario.coupledThermalSupplier());
        assertEquals("coolingSnapshotSupplier must not return null",
                assertThrows(NullPointerException.class, () -> nullCooling.capture(tick)).getMessage());

        DatacenterSimulationStepSnapshotProvider nullCoupled = new DatacenterSimulationStepSnapshotProvider(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), () -> null);
        assertEquals("coupledThermalSnapshotSupplier must not return null",
                assertThrows(NullPointerException.class, () -> nullCoupled.capture(tick)).getMessage());
    }

    @Test
    void shouldCaptureTheLegacyRouteWithoutCoupledThermalData() throws IOException {
        RecorderScenario scenario = RecorderScenario.uncoupled(directory);

        DatacenterSimulationStepSnapshot step = provider(scenario).capture(scenario.step()).stepSnapshot();

        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertTrue(step.operationalSnapshot().roomAirSnapshot().isEmpty());
        assertTrue(step.facilityEnergySnapshot().isEmpty());
    }

    @Test
    void shouldProduceWhatTheRecorderRecordsForAnEquivalentState() throws IOException {
        RecorderScenario recorded = RecorderScenario.coupled(directory);
        RecorderScenario captured = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = recorded.recorder();
        DatacenterSimulationStepSnapshotProvider provider = provider(captured);

        for (int tick = 0; tick < 4; tick++) {
            DatacenterSimulationStepSnapshot fromRecorder = recorder.record(recorded.step());
            DatacenterSimulationStepSnapshot fromCapture = provider.capture(captured.step()).stepSnapshot();

            assertEquals(StepSnapshotDump.of(fromRecorder), StepSnapshotDump.of(fromCapture));
        }
    }

    private static DatacenterSimulationStepSnapshotProvider provider(RecorderScenario scenario) {
        return new DatacenterSimulationStepSnapshotProvider(scenario.energyProvider(),
                scenario.temperatureProvider(), scenario.healthProvider(), scenario.operationalProvider(),
                scenario.coolingSupplier(), scenario.coupledThermalSupplier());
    }
}

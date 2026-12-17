package com.cpz.sim.datacenter.history;

import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshot;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.system.EnergyConsumptionSystem;
import com.cpz.sim.datacenter.system.ServerHealthSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterization of {@link DatacenterSimulationHistoryRecorder} as published in MS04e.
 *
 * <p>These tests state the observed behaviour of the recorder before the capture was extracted:
 * the order in which it reaches its collaborators, how many times it reaches each of them, how the
 * step snapshot is assembled, when each history is written, and what survives a failure. They are
 * written against the recorder's own public surface, so they keep holding whoever builds the step
 * snapshot underneath.</p>
 *
 * @author CPZ
 */
class DatacenterSimulationHistoryRecorderTest {

    /** Temperature written by the probes; far from every value the scenario produces by itself. */
    private static final double PROBE_TEMPERATURE_CELSIUS = 55.0;

    @TempDir
    Path directory;

    // ---------------------------------------------------------------- constructors

    @Test
    void shouldValidateCanonicalConstructorArgumentsInDeclaredOrder() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);

        assertEquals("coupledThermalSnapshotSupplier must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(null, null, null, null, null, null, null, null))
                .getMessage());
        assertEquals("energySnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(null, null, null, null, null, null, null,
                        Optional::empty)).getMessage());
        assertEquals("temperatureSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(), null, null, null, null,
                        null, null, Optional::empty)).getMessage());
        assertEquals("healthSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(),
                        scenario.temperatureProvider(), null, null, null, null, null, Optional::empty)).getMessage());
        assertEquals("operationalSnapshotProvider must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), null, null, null, null,
                        Optional::empty)).getMessage());
        assertEquals("coolingSnapshotSupplier must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), scenario.operationalProvider(),
                        null, null, null, Optional::empty)).getMessage());
        assertEquals("history must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), scenario.operationalProvider(),
                        Optional::empty, null, null, Optional::empty)).getMessage());
        assertEquals("hotAisleTemperatureHistoryRecorder must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(scenario.energyProvider(),
                        scenario.temperatureProvider(), scenario.healthProvider(), scenario.operationalProvider(),
                        Optional::empty, new DatacenterSimulationHistory(), null, Optional::empty)).getMessage());
    }

    @Test
    void shouldValidateTheHotAisleRecorderBeforeEveryOtherArgument() {
        assertEquals("hotAisleTemperatureHistoryRecorder must not be null", assertThrows(NullPointerException.class,
                () -> new DatacenterSimulationHistoryRecorder(null, null, null, null, null, null,
                        (HotAisleTemperatureHistoryRecorder) null)).getMessage());
    }

    @Test
    void shouldDefaultToNoCoolingNoCouplingAndAFreshHistory() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider());

        assertTrue(recorder.history().isEmpty());
        assertTrue(recorder.hotAisleTemperatureHistory().isEmpty());

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.coolingSnapshot().isEmpty());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertFalse(step.hasAnyCoolingSnapshot());
        assertTrue(step.operationalSnapshot().roomCoolingSnapshot().isEmpty());
        assertEquals(1, recorder.history().size());
        assertTrue(recorder.hotAisleTemperatureHistory().isEmpty());
    }

    @Test
    void shouldDefaultToNoCouplingWhenOnlyACoolingSupplierIsGiven() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier());

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertTrue(step.rackCoolingSnapshot().isEmpty());
        assertTrue(step.facilityEnergySnapshot().isEmpty());
        assertTrue(recorder.hotAisleTemperatureHistory().isEmpty());
    }

    @Test
    void shouldAttachTheHotAisleHistoryWithoutCoolingSupplier() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), hotAisle);

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.coolingSnapshot().isEmpty());
        assertSame(hotAisle.history(), recorder.hotAisleTemperatureHistory().orElseThrow());
        for (String code : scenario.hotAisleCodes())
            assertEquals(1, recorder.hotAisleTemperatureHistory().orElseThrow().samples(code).size());
    }

    @Test
    void shouldUseTheGivenHistoryInstance() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistory history = new DatacenterSimulationHistory();
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), history);

        assertSame(history, recorder.history());
        recorder.record(scenario.step());
        assertEquals(1, history.size());
    }

    @Test
    void shouldAcceptTheSevenArgumentConstructorWithAHotAisleRecorder() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistory history = new DatacenterSimulationHistory();
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), history, hotAisle);

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertSame(history, recorder.history());
        assertSame(hotAisle.history(), recorder.hotAisleTemperatureHistory().orElseThrow());
    }

    // ---------------------------------------------------------------- capture order

    @Test
    void shouldValidateTheTickBeforeReachingAnyProvider() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        CallLog log = new CallLog();
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = probingRecorder(scenario, log, new DatacenterSimulationHistory(),
                Optional.of(hotAisle), () -> { });

        assertEquals("tick must not be null",
                assertThrows(NullPointerException.class, () -> recorder.record(null)).getMessage());

        assertEquals(List.of(), log.calls());
        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes())
            assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldReachEveryObservableCollaboratorOnceAndInOrder() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        CallLog log = new CallLog();
        DatacenterSimulationHistoryRecorder recorder = probingRecorder(scenario, log,
                new DatacenterSimulationHistory(), Optional.empty(), () -> { });

        recorder.record(scenario.step());

        assertEquals(List.of("energy", "health", "cooling", "coupled"), log.calls());

        recorder.record(scenario.step());

        assertEquals(List.of("energy", "health", "cooling", "coupled", "energy", "health", "cooling", "coupled"),
                log.calls());
    }

    @Test
    void shouldReadTheTemperatureProviderAfterTheEnergyProvider() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        CallLog log = new CallLog();
        DatacenterSimulationHistoryRecorder recorder = probingRecorder(scenario, log,
                new DatacenterSimulationHistory(), Optional.empty(),
                new MutateOn("energy", log, scenario));

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
            assertEquals(PROBE_TEMPERATURE_CELSIUS, server.temperatureCelsius());
    }

    @Test
    void shouldReadTheTemperatureProviderBeforeTheHealthProvider() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        CallLog log = new CallLog();
        DatacenterSimulationHistoryRecorder recorder = probingRecorder(scenario, log,
                new DatacenterSimulationHistory(), Optional.empty(),
                new MutateOn("health", log, scenario));
        SimulationTick tick = scenario.step();

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> recorder.record(tick));

        assertTrue(failure.getMessage().startsWith("Inconsistent temperatureCelsius for server: "),
                failure.getMessage());
        assertTrue(recorder.history().isEmpty());
    }

    @Test
    void shouldNotReadTheTemperatureProviderAgainAfterTheSuppliers() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        CallLog log = new CallLog();
        DatacenterSimulationHistoryRecorder recorder = probingRecorder(scenario, log,
                new DatacenterSimulationHistory(), Optional.empty(),
                new MutateOn("cooling", log, scenario));

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
            assertNotEquals(PROBE_TEMPERATURE_CELSIUS, server.temperatureCelsius());
    }

    // ---------------------------------------------------------------- supplier contracts

    @Test
    void shouldRejectANullCoolingSupplierResultWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), () -> null, new DatacenterSimulationHistory(),
                Optional.of(hotAisle), scenario.coupledThermalSupplier());
        SimulationTick tick = scenario.step();

        assertEquals("coolingSnapshotSupplier must not return null",
                assertThrows(NullPointerException.class, () -> recorder.record(tick)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldRejectANullCoupledSupplierResultWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), new DatacenterSimulationHistory(),
                Optional.of(hotAisle), () -> null);
        SimulationTick tick = scenario.step();

        assertEquals("coupledThermalSnapshotSupplier must not return null",
                assertThrows(NullPointerException.class, () -> recorder.record(tick)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldAcceptEmptyOptionalsFromBothSuppliers() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), Optional::empty, new DatacenterSimulationHistory(),
                Optional.empty(), Optional::empty);

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.coolingSnapshot().isEmpty());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertEquals(1, recorder.history().size());
    }

    // ---------------------------------------------------------------- step composition

    @Test
    void shouldAssembleTheStepFromTheSameReadsAndProjections() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = scenario.recorder();

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        CoolingSnapshot cooling = scenario.composition().coolingSnapshot().orElseThrow();
        CoupledRoomThermalSnapshot thermal = scenario.composition().coupledThermalSnapshot().orElseThrow();
        assertEquals(Optional.of(cooling), step.coolingSnapshot());
        assertEquals(Optional.of(thermal), step.coupledThermalSnapshot());
        DatacenterOperationalSnapshot operational = step.operationalSnapshot();
        assertEquals(Optional.of(thermal.roomAir()), operational.roomAirSnapshot());
        assertEquals(thermal.rackCoolingSnapshot(), operational.rackCoolingSnapshot());
        assertEquals(thermal.facilityEnergySnapshot(), operational.facilityEnergySnapshot());
        assertEquals(Optional.of(cooling), operational.roomCoolingSnapshot());
        assertEquals(thermal.rackCoolingSnapshot(), step.rackCoolingSnapshot());
        assertEquals(thermal.facilityEnergySnapshot(), step.facilityEnergySnapshot());
        assertEquals(step.tickIndex(), operational.tickIndex());
        assertEquals(step.elapsedSeconds(), operational.elapsedSeconds());
        assertEquals(step.tickIndex(), step.energySnapshot().tickIndex());
        assertEquals(step.tickIndex(), step.temperatureSnapshot().tickIndex());
        assertEquals(step.tickIndex(), step.healthSnapshot().tickIndex());
    }

    @Test
    void shouldBuildTheSameStepAsASeparateCaptureOverEquivalentState() throws IOException {
        RecorderScenario recorded = RecorderScenario.coupled(directory);
        RecorderScenario mirrored = RecorderScenario.coupled(directory);
        for (int tick = 0; tick < 3; tick++) {
            DatacenterSimulationStepSnapshot step = recorded.recorder().record(recorded.step());
            SimulationTick mirroredTick = mirrored.step();
            DatacenterSimulationStepSnapshot mirroredStep = new DatacenterSimulationStepSnapshot(
                    mirrored.energyProvider().snapshot(mirroredTick),
                    mirrored.temperatureProvider().snapshot(mirroredTick),
                    mirrored.healthProvider().snapshot(mirroredTick),
                    mirrored.composition().coolingSnapshot(),
                    mirrored.operationalProvider().snapshot(
                            mirrored.energyProvider().snapshot(mirroredTick),
                            mirrored.temperatureProvider().snapshot(mirroredTick),
                            mirrored.healthProvider().snapshot(mirroredTick),
                            mirrored.composition().coolingSnapshot(),
                            mirrored.composition().coupledThermalSnapshot()
                                    .map(CoupledRoomThermalSnapshot::roomAir),
                            mirrored.composition().coupledThermalSnapshot()
                                    .flatMap(CoupledRoomThermalSnapshot::rackCoolingSnapshot),
                            mirrored.composition().coupledThermalSnapshot()
                                    .flatMap(CoupledRoomThermalSnapshot::facilityEnergySnapshot)),
                    mirrored.composition().coupledThermalSnapshot());

            assertEquals(StepSnapshotDump.of(mirroredStep), StepSnapshotDump.of(step));
        }
    }

    @Test
    void shouldKeepRetainedStepsStableWhileTheSimulationContinues() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = scenario.recorder();
        DatacenterSimulationStepSnapshot first = recorder.record(scenario.step());
        String dumpWhenCaptured = StepSnapshotDump.of(first);

        for (int tick = 0; tick < 4; tick++) recorder.record(scenario.step());

        assertEquals(dumpWhenCaptured, StepSnapshotDump.of(first));
        assertSame(first, recorder.history().snapshots().getFirst());

        recorder.clear();

        assertEquals(dumpWhenCaptured, StepSnapshotDump.of(first));
    }

    @Test
    void shouldCaptureTheLegacyRouteWithoutCoupledThermalData() throws IOException {
        RecorderScenario scenario = RecorderScenario.uncoupled(directory);
        DatacenterSimulationHistoryRecorder recorder = scenario.recorder();

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.coupledThermalSnapshot().isEmpty());
        assertTrue(step.rackCoolingSnapshot().isEmpty());
        assertTrue(step.facilityEnergySnapshot().isEmpty());
        assertTrue(step.operationalSnapshot().roomAirSnapshot().isEmpty());
        assertTrue(step.hasAnyCoolingSnapshot());
        assertFalse(step.hasRackCoolingSnapshot());
    }

    @Test
    void shouldLeaveCoolingFiguresUndefinedWithoutAnyCoolingCapture() throws IOException {
        RecorderScenario scenario = RecorderScenario.uncoupled(directory);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider());

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertFalse(step.hasAnyCoolingSnapshot());
        assertTrue(Double.isNaN(step.operationalSnapshot().coolingPowerWatts()));
        assertTrue(Double.isNaN(step.operationalSnapshot().totalFacilityPowerWatts()));
        assertTrue(Double.isNaN(step.operationalSnapshot().pue()));
        assertTrue(step.globalCoolingCapacityUtilization().isEmpty());
    }

    // ---------------------------------------------------------------- writing

    @Test
    void shouldReturnTheRecordedInstance() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = scenario.recorder();

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        assertSame(step, recorder.history().latest().orElseThrow());
        assertSame(step, recorder.history().find(step.tickIndex()).orElseThrow());
    }

    @Test
    void shouldRecordEveryTickInOrderInBothHistories() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder =
                scenario.recorder(new DatacenterSimulationHistory(), Optional.of(hotAisle));
        List<DatacenterSimulationStepSnapshot> captured = new ArrayList<>();

        for (int tick = 0; tick < 5; tick++) captured.add(recorder.record(scenario.step()));

        assertEquals(5, recorder.history().size());
        assertEquals(captured, recorder.history().snapshots());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L),
                recorder.history().snapshots().stream().map(DatacenterSimulationStepSnapshot::tickIndex).toList());
        HotAisleTemperatureHistory hotAisleHistory = recorder.hotAisleTemperatureHistory().orElseThrow();
        for (String code : scenario.hotAisleCodes()) {
            assertEquals(5, hotAisleHistory.samples(code).size());
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L),
                    hotAisleHistory.samples(code).stream().map(HotAisleTemperatureSample::tickIndex).toList());
        }
    }

    @Test
    void shouldRecordTheHotAisleAverageOfTheCapturedOperationalSnapshot() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder =
                scenario.recorder(new DatacenterSimulationHistory(), Optional.of(hotAisle));

        DatacenterSimulationStepSnapshot step = recorder.record(scenario.step());

        for (String code : scenario.hotAisleCodes()) {
            double weightedSum = 0.0;
            int onlineServers = 0;
            for (RackOperationalSnapshot rack : step.operationalSnapshot().racks().values()) {
                if (!code.equals(scenario.hotAisleCodeResolver().apply(rack.location()))) continue;
                if (!rack.hasOnlineServers() || !Double.isFinite(rack.averageOnlineTemperatureCelsius())) continue;
                weightedSum += rack.averageOnlineTemperatureCelsius() * rack.onlineServerCount();
                onlineServers += rack.onlineServerCount();
            }
            HotAisleTemperatureSample sample = hotAisle.history().samples(code).getFirst();
            assertEquals(weightedSum / onlineServers, sample.averageTemperatureCelsius());
            assertEquals(step.tickIndex(), sample.tickIndex());
        }
    }

    @Test
    void shouldWriteTheHotAisleHistoryBeforeTheStepHistory() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistory shared = new DatacenterSimulationHistory();
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder first = scenario.recorder(shared, Optional.empty());
        DatacenterSimulationHistoryRecorder second = scenario.recorder(shared, Optional.of(hotAisle));
        SimulationTick tick = scenario.step();
        DatacenterSimulationStepSnapshot already = first.record(tick);

        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> second.record(tick));

        assertEquals("A snapshot for tickIndex already exists: " + already.tickIndex(), failure.getMessage());
        assertEquals(1, shared.size());
        assertSame(already, shared.latest().orElseThrow());
        for (String code : scenario.hotAisleCodes())
            assertEquals(1, hotAisle.history().samples(code).size());
    }

    @Test
    void shouldRejectATickThatIsNotNewerThanTheLatestRecordedOne() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider());
        SimulationTick first = scenario.step();
        recorder.record(scenario.step());

        assertEquals("snapshot tickIndex must be greater than the latest recorded tickIndex",
                assertThrows(IllegalArgumentException.class, () -> recorder.record(first)).getMessage());
        assertEquals(1, recorder.history().size());
        assertEquals(2L, recorder.history().latest().orElseThrow().tickIndex());
    }

    @Test
    void shouldLeaveBothHistoriesIntactWhenTheCaptureFails() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        FailingSupplier<CoupledRoomThermalSnapshot> coupled =
                new FailingSupplier<>(scenario.coupledThermalSupplier());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), new DatacenterSimulationHistory(),
                Optional.of(hotAisle), coupled);
        recorder.record(scenario.step());
        String historyAfterFirstTick = StepSnapshotDump.of(recorder.history());
        String hotAisleAfterFirstTick =
                StepSnapshotDump.of(hotAisle.history(), scenario.hotAisleCodes());
        coupled.failWith(new IllegalStateException("capture failed"));
        SimulationTick second = scenario.step();

        assertEquals("capture failed",
                assertThrows(IllegalStateException.class, () -> recorder.record(second)).getMessage());

        assertEquals(historyAfterFirstTick, StepSnapshotDump.of(recorder.history()));
        assertEquals(hotAisleAfterFirstTick, StepSnapshotDump.of(hotAisle.history(), scenario.hotAisleCodes()));
    }

    @Test
    void shouldRejectAStaleCoolingCaptureWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        scenario.step();
        Optional<CoolingSnapshot> stale = scenario.composition().coolingSnapshot();
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), () -> stale, new DatacenterSimulationHistory(),
                Optional.of(hotAisle), scenario.coupledThermalSupplier());
        SimulationTick second = scenario.step();

        assertEquals("Cooling snapshot must have the same tickIndex",
                assertThrows(IllegalArgumentException.class, () -> recorder.record(second)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldRejectAStaleCoupledCaptureWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        scenario.step();
        Optional<CoupledRoomThermalSnapshot> stale = scenario.composition().coupledThermalSnapshot();
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), new DatacenterSimulationHistory(),
                Optional.of(hotAisle), () -> stale);
        SimulationTick second = scenario.step();

        assertEquals("rack cooling must have the same tick and elapsed time",
                assertThrows(IllegalArgumentException.class, () -> recorder.record(second)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldRejectAStaleRoomAirCaptureWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        scenario.step();
        CoupledRoomThermalSnapshot staleRoomAirOnly = new CoupledRoomThermalSnapshot(
                scenario.composition().coupledThermalSnapshot().orElseThrow().roomAir(),
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(), scenario.healthProvider(),
                scenario.operationalProvider(), scenario.coolingSupplier(), new DatacenterSimulationHistory(),
                Optional.of(hotAisle), () -> Optional.of(staleRoomAirOnly));
        SimulationTick second = scenario.step();

        assertEquals("room air must represent the same tick and elapsed time",
                assertThrows(IllegalArgumentException.class, () -> recorder.record(second)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldPropagateAProviderFailureWithoutWritingAnything() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                scenario.energyProvider(), scenario.temperatureProvider(),
                new FailingHealthProvider(scenario.datacenter(), scenario.composition().healthSystem(),
                        scenario.temperatureSystem()),
                scenario.operationalProvider(), scenario.coolingSupplier(), new DatacenterSimulationHistory(),
                Optional.of(hotAisle), scenario.coupledThermalSupplier());
        SimulationTick tick = scenario.step();

        assertEquals("health provider failed",
                assertThrows(IllegalStateException.class, () -> recorder.record(tick)).getMessage());

        assertTrue(recorder.history().isEmpty());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));
    }

    @Test
    void shouldClearBothHistoriesAndKeepRecording() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        HotAisleTemperatureHistoryRecorder hotAisle =
                new HotAisleTemperatureHistoryRecorder(scenario.hotAisleCodeResolver());
        DatacenterSimulationHistoryRecorder recorder =
                scenario.recorder(new DatacenterSimulationHistory(), Optional.of(hotAisle));
        for (int tick = 0; tick < 3; tick++) recorder.record(scenario.step());

        recorder.clear();

        assertTrue(recorder.history().isEmpty());
        assertEquals(0, recorder.history().size());
        for (String code : scenario.hotAisleCodes()) assertEquals(List.of(), hotAisle.history().samples(code));

        recorder.clear();
        assertTrue(recorder.history().isEmpty());

        DatacenterSimulationStepSnapshot afterClear = recorder.record(scenario.step());

        assertEquals(1, recorder.history().size());
        assertEquals(4L, afterClear.tickIndex());
        for (String code : scenario.hotAisleCodes())
            assertEquals(1, hotAisle.history().samples(code).size());
    }

    @Test
    void shouldClearOnlyTheStepHistoryWhenNoHotAisleRecorderIsAttached() throws IOException {
        RecorderScenario scenario = RecorderScenario.coupled(directory);
        DatacenterSimulationHistoryRecorder recorder = scenario.recorder();
        recorder.record(scenario.step());

        recorder.clear();

        assertTrue(recorder.history().isEmpty());
        assertTrue(recorder.hotAisleTemperatureHistory().isEmpty());
    }

    // ---------------------------------------------------------------- probes

    private DatacenterSimulationHistoryRecorder probingRecorder(
            RecorderScenario scenario,
            CallLog log,
            DatacenterSimulationHistory history,
            Optional<HotAisleTemperatureHistoryRecorder> hotAisle,
            Runnable sideEffect
    ) {
        EnergyConsumptionSnapshotProvider energy = scenario.energyProvider(new ProbingEnergySystem(
                scenario.datacenter(), scenario.composition().energySystem(), log, sideEffect));
        HealthSnapshotProvider health = new ProbingHealthProvider(scenario.datacenter(),
                scenario.composition().healthSystem(), scenario.temperatureSystem(), log, sideEffect);
        Supplier<Optional<CoolingSnapshot>> cooling = () -> {
            log.add("cooling");
            sideEffect.run();
            return scenario.composition().coolingSnapshot();
        };
        Supplier<Optional<CoupledRoomThermalSnapshot>> coupled = () -> {
            log.add("coupled");
            sideEffect.run();
            return scenario.composition().coupledThermalSnapshot();
        };
        return new DatacenterSimulationHistoryRecorder(energy, scenario.temperatureProvider(), health,
                scenario.operationalProvider(), cooling, history, hotAisle, coupled);
    }

    /** Records the order in which the recorder reaches each observable collaborator. */
    private static final class CallLog {

        private final List<String> calls = new ArrayList<>();

        void add(String name) {
            calls.add(name);
        }

        List<String> calls() {
            return List.copyOf(calls);
        }

        String last() {
            return calls.isEmpty() ? "" : calls.getLast();
        }
    }

    /** Overwrites every stored temperature right after one named collaborator is reached. */
    private record MutateOn(String collaborator, CallLog log, RecorderScenario scenario) implements Runnable {

        @Override
        public void run() {
            if (collaborator.equals(log.last())) scenario.setEveryServerTemperature(PROBE_TEMPERATURE_CELSIUS);
        }
    }

    /** Energy system that logs the single accumulated-energy read and delegates the value. */
    private static final class ProbingEnergySystem extends EnergyConsumptionSystem {

        private final EnergyConsumptionSystem delegate;
        private final CallLog log;
        private final Runnable sideEffect;

        private ProbingEnergySystem(Datacenter datacenter, EnergyConsumptionSystem delegate, CallLog log,
                Runnable sideEffect) {
            super(datacenter);
            this.delegate = delegate;
            this.log = log;
            this.sideEffect = sideEffect;
        }

        @Override
        public double getConsumedEnergyWh() {
            log.add("energy");
            sideEffect.run();
            return delegate.getConsumedEnergyWh();
        }
    }

    /** Health provider that logs its single capture and delegates it. */
    private static final class ProbingHealthProvider extends HealthSnapshotProvider {

        private final CallLog log;
        private final Runnable sideEffect;

        private ProbingHealthProvider(Datacenter datacenter, ServerHealthSystem healthSystem,
                TemperatureSystem temperatureSystem, CallLog log, Runnable sideEffect) {
            super(datacenter, healthSystem, temperatureSystem);
            this.log = log;
            this.sideEffect = sideEffect;
        }

        @Override
        public HealthSnapshot snapshot(SimulationTick tick) {
            log.add("health");
            sideEffect.run();
            return super.snapshot(tick);
        }
    }

    /** Health provider that always fails, to characterize a capture that cannot complete. */
    private static final class FailingHealthProvider extends HealthSnapshotProvider {

        private FailingHealthProvider(Datacenter datacenter, ServerHealthSystem healthSystem,
                TemperatureSystem temperatureSystem) {
            super(datacenter, healthSystem, temperatureSystem);
        }

        @Override
        public HealthSnapshot snapshot(SimulationTick tick) {
            throw new IllegalStateException("health provider failed");
        }
    }

    /** Supplier that delegates until it is armed to fail. */
    private static final class FailingSupplier<T> implements Supplier<Optional<T>> {

        private final Supplier<Optional<T>> delegate;
        private RuntimeException failure;

        private FailingSupplier(Supplier<Optional<T>> delegate) {
            this.delegate = delegate;
        }

        void failWith(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public Optional<T> get() {
            if (failure != null) throw failure;
            return delegate.get();
        }
    }
}

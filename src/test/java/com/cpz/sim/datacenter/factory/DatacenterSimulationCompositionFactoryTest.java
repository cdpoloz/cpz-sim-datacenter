package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.cooling.CoolingSnapshotCoordinator;
import com.cpz.sim.datacenter.cooling.DatacenterCoolingTickInputProvider;
import com.cpz.sim.datacenter.factory.CompositionStageProbe.StageEffects;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerGroupDefinition;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.system.CoolingSystem;
import com.cpz.sim.datacenter.system.CoupledRoomTemperatureSystem;
import com.cpz.sim.datacenter.system.EnergyConsumptionSystem;
import com.cpz.sim.datacenter.system.PowerConsumptionSystem;
import com.cpz.sim.datacenter.system.PowerInputSystem;
import com.cpz.sim.datacenter.system.RackTemperatureInputSystem;
import com.cpz.sim.datacenter.system.ServerHealthSystem;
import com.cpz.sim.datacenter.system.ServerThermalProtectionSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.system.WorkloadSystem;
import com.cpz.sim.datacenter.temperature.CoolingSnapshotTemperatureReferenceProvider;
import com.cpz.sim.datacenter.temperature.SimpleServerTemperatureModel;
import com.cpz.sim.datacenter.workload.ConstantWorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the centralized composition registers the interactive tick the UI used to assemble.
 *
 * <p>Stages are identified by the state they change, never by their class, so the traces are
 * directly comparable with the F05a characterization of the UI. The relative-order assertions are
 * derived from the documented causal contract rather than from the recorded sequence: input
 * precedes cooling, cooling precedes the thermal update on the uncoupled route, health reads the
 * completed thermal state and energy closes the tick.</p>
 *
 * @author CPZ
 */
class DatacenterSimulationCompositionFactoryTest {

    /** Above the configured throttling threshold and below the shutdown threshold of the fixture. */
    private static final double THROTTLING_CELSIUS = 95.0;

    /**
     * Absolute slack of the energy comparisons, in watt-hours.
     *
     * <p>The ledger adds {@code sum(float power) * seconds / 3600} in double precision and the
     * expectation repeats that arithmetic over the same published values in the same order, so the
     * only difference is double rounding, around 1e-16 relative. This floor keeps the comparison
     * meaningful when the expected value is zero or near it, where a relative slack vanishes:
     * 1e-9 Wh is 3.6 microjoules, far below any real double counting.</p>
     */
    private static final double ENERGY_ABSOLUTE_TOLERANCE_WH = 1e-9;

    /**
     * Relative slack of the energy comparisons.
     *
     * <p>Applied to the magnitude being compared so the accumulated ledger keeps the same margin
     * as it grows. Seven orders of magnitude above the rounding actually observed, and seven below
     * the smallest error a miscounted tick would produce.</p>
     */
    private static final double ENERGY_RELATIVE_TOLERANCE = 1e-9;

    /** Shorter deterministic step used to check that the ledger follows the real tick duration. */
    private static final Duration SHORT_TICK = Duration.ofSeconds(30);

    @TempDir
    Path directory;

    static List<CompositionScenario> admitted() {
        return CompositionScenario.admitted();
    }

    static List<CompositionScenario> resetScenarios() {
        return List.of(
                CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected"),
                CompositionScenario.named("UTILIZATION-coupled-RACK-protected"),
                CompositionScenario.named("POWER-coupled-SERVER-unprotected"),
                CompositionScenario.named("TEMPERATURE-legacy-AISLE-unprotected"));
    }

    static List<CompositionScenario> referenceScenarios() {
        return List.of(
                CompositionScenario.named("UTILIZATION-legacy-SERVER-protected"),
                CompositionScenario.named("UTILIZATION-coupled-SERVER-unprotected"),
                CompositionScenario.named("POWER-legacy-RACK-protected"),
                CompositionScenario.named("POWER-coupled-RACK-protected"),
                CompositionScenario.named("TEMPERATURE-legacy-RACK-protected"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("admitted")
    void admittedCompositionsRegisterOneOrderedStageSequencePerTick(CompositionScenario scenario) throws IOException {
        var harness = scenario.harness(directory);
        var probe = harness.engine();
        assertEquals(scenario.expectedSystemCount(), probe.systemCount(), scenario.id());
        assertTrue(harness.composition().coolingSnapshot().isEmpty(), "no cooling capture exists before the first tick");
        assertTrue(harness.composition().coupledThermalSnapshot().isEmpty(), "no thermal capture exists before the first tick");
        assertEquals(0, probe.currentTick().index(), "registration must not advance the clock");

        if (scenario.thermalProtection()) harness.primeTemperatures(THROTTLING_CELSIUS);
        harness.primeHealthStage();
        DatacenterSimulationStepSnapshot first = harness.step();
        String context = scenario.id() + " " + probe.registeredTypeNames();
        System.out.println("F05b stage trace " + context + " -> " + probe.lastTickStages());

        assertEquals(scenario.expectedStages(), probe.lastTickStages(), context);
        int temperatureStage = probe.singlePositionWhere(StageEffects::serverTemperature, "writes server temperatures");
        int coolingStage = probe.singlePositionWhere(StageEffects::coolingCapture, "captures cooling");
        int statusStage = probe.singlePositionWhere(StageEffects::hardwareStatus, "publishes hardware status");
        int energyStage = probe.singlePositionWhere(StageEffects::accumulatedEnergy, "accumulates energy");
        int lastInputStage = probe.lastTickEffects().stream().filter(StageEffects::input)
                .mapToInt(StageEffects::position).max().orElseThrow();

        assertTrue(lastInputStage < coolingStage, context + ": cooling must observe the published input");
        if (scenario.roomAirModel())
            assertEquals(temperatureStage, coolingStage, context + ": the coupled owner captures its own cooling");
        else if (scenario.dataInputMode() == DatacenterDataInputMode.TEMPERATURE_DRIVEN)
            assertEquals(lastInputStage, temperatureStage, context + ": observed telemetry is the only thermal writer");
        else
            assertTrue(coolingStage < temperatureStage, context + ": the coordinator runs between input and the update");
        assertTrue(temperatureStage < statusStage, context + ": health reads the completed thermal state");
        assertTrue(statusStage < energyStage, context + ": energy closes the tick");
        assertEquals(probe.lastTickEffects().size() - 1, energyStage, context + ": energy is the last stage");

        assertTrue(first.coolingSnapshot().isPresent(), context);
        assertEquals(scenario.roomAirModel(), first.operationalSnapshot().roomAirSnapshot().isPresent(), context);
        assertEquals(scenario.roomAirModel(), first.coupledThermalSnapshot().isPresent(), context);
        assertEquals(scenario.roomAirModel(), harness.composition().rackCoolingSystem().isPresent(), context);
        assertEquals(1, first.tickIndex(), context);
        assertEquals(60.0, first.elapsedSeconds(), 0.0, context);
        var ledger = new EnergyLedgerCheck(context, scenario.tickDuration());
        ledger.verify(first, probe.currentTick(), 1);

        harness.primeHealthStage();
        DatacenterSimulationStepSnapshot second = harness.step();
        assertEquals(2, second.tickIndex(), context);
        // Only the positions are asserted again: a throttled server republishes the value it already
        // had, so a stage that changed nothing on this tick is labelled "none" without moving.
        assertEquals(temperatureStage, probe.singlePositionWhere(StageEffects::serverTemperature, "writes temperatures"), context);
        assertEquals(coolingStage, probe.singlePositionWhere(StageEffects::coolingCapture, "captures cooling"), context);
        assertEquals(statusStage, probe.singlePositionWhere(StageEffects::hardwareStatus, "publishes status"), context);
        assertEquals(energyStage, probe.singlePositionWhere(StageEffects::accumulatedEnergy, "accumulates energy"), context);
        ledger.verify(second, probe.currentTick(), 2);
        assertNotSame(first.coolingSnapshot().orElseThrow(), second.coolingSnapshot().orElseThrow(), context);
        assertEquals(first.coolingSnapshot().orElseThrow(), harness.recorder().history().latest(2).getFirst().coolingSnapshot().orElseThrow(),
                context + ": an earlier capture is never rewritten");
        assertEquals(2, harness.recorder().history().size(), context);
    }

    @Test
    void uncoupledRouteSuppliesTheCaptureTheThermalReferenceNeedsOnTheFirstStep() throws IOException {
        var scenario = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected");
        var definition = scenario.definition(directory);
        var datacenter = new DatacenterFactory().create(definition);
        var options = new TemperatureSystemOptionsFactory().create(definition);
        var cooling = new CoolingSystem(new CoolingConfigurationFactory().create(definition, datacenter).orElseThrow());
        var reference = new CoolingSnapshotTemperatureReferenceProvider(cooling.configuration());
        var temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel(), reference);
        var inputOnly = new SimulationEngine(new SimulationClock(CompositionScenario.defaultTickDuration()));
        new DatacenterInputPipelineFactory().registerInputSystems(inputOnly, definition, datacenter, temperatures,
                options, new ConstantWorkloadSource(0.5), null);

        // The input factory alone registers input and the thermal update only, with nothing in between.
        assertEquals(3, inputOnly.systemCount());
        var failure = assertThrows(IllegalStateException.class, inputOnly::step,
                "the thermal update has no cooling capture to read its reference temperature from");
        assertTrue(failure.getMessage().contains("cooling snapshot has not been initialized"), failure.getMessage());

        var harness = scenario.harness(definition);
        assertTrue(harness.composition().coolingSnapshot().isEmpty(), "the reference starts empty, as it does today");
        harness.primeHealthStage();
        assertDoesNotThrow(harness::step, "the composition publishes the capture before the thermal update");
        assertEquals(List.of("utilization", "power", "cooling", "temperature", "status", "energy"),
                harness.engine().lastTickStages());
        assertTrue(harness.composition().coolingSnapshot().isPresent(), "the capture of the tick is available");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("referenceScenarios")
    void reproducesAnIndependentReferenceAssemblyOfTheSameSystems(CompositionScenario scenario) throws IOException {
        var definition = scenario.definition(directory);
        var composed = scenario.harness(definition);
        var reference = referenceHarness(definition);
        assertEquals(composed.engine().systemCount(), reference.engine().systemCount(), scenario.id());

        for (int tick = 1; tick <= 3; tick++) {
            if (scenario.thermalProtection() && tick == 1) {
                composed.primeTemperatures(THROTTLING_CELSIUS);
                reference.primeTemperatures(THROTTLING_CELSIUS);
            }
            composed.primeHealthStage();
            reference.primeHealthStage();
            DatacenterSimulationStepSnapshot expected = reference.step();
            DatacenterSimulationStepSnapshot actual = composed.step();
            assertEquals(reference.engine().lastTickStages(), composed.engine().lastTickStages(),
                    scenario.id() + " tick " + tick + ": stage sequence");
            assertSameObservables(expected, actual, scenario.id() + " tick " + tick);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resetScenarios")
    void engineResetReplaysTheFirstTicksWithTheSameObservables(CompositionScenario scenario) throws IOException {
        assertSameAfterReset(scenario, scenario.harness(directory));
    }

    /**
     * Runs two ticks, resets, runs two more and compares every observable including the ledger.
     *
     * @return the independently accumulated energy expectation of the replayed run, in watt-hours
     */
    private double assertSameAfterReset(CompositionScenario scenario, CompositionScenario.Harness harness) {
        var ledger = new EnergyLedgerCheck(scenario.id(), scenario.tickDuration());
        List<DatacenterSimulationStepSnapshot> original = new ArrayList<>();
        List<List<String>> originalStages = new ArrayList<>();
        for (int tick = 1; tick <= 2; tick++) {
            if (scenario.thermalProtection() && tick == 1) harness.primeTemperatures(THROTTLING_CELSIUS);
            harness.primeHealthStage();
            DatacenterSimulationStepSnapshot captured = harness.step();
            ledger.verify(captured, harness.engine().currentTick(), tick);
            original.add(captured);
            originalStages.add(harness.engine().lastTickStages());
        }
        assertEquals(scenario.expectedStages(), originalStages.getFirst(), scenario.id());
        double originalAccumulatedWh = ledger.expectedAccumulatedWh();

        harness.engine().reset();
        assertEquals(java.util.stream.IntStream.range(0, scenario.expectedSystemCount()).boxed().toList(),
                harness.engine().lastResetOrder(), scenario.id() + ": reset follows the registration order");
        harness.recorder().clear();
        ledger.restart();
        assertTrue(harness.composition().coolingSnapshot().isEmpty(), scenario.id() + ": reset clears the cooling capture");
        assertTrue(harness.composition().coupledThermalSnapshot().isEmpty(), scenario.id() + ": reset clears the thermal capture");
        assertEquals(0.0, harness.composition().energySystem().getConsumedEnergyWh(), 0.0,
                scenario.id() + ": reset returns the ledger to zero");

        for (int tick = 1; tick <= 2; tick++) {
            if (scenario.thermalProtection() && tick == 1) harness.primeTemperatures(THROTTLING_CELSIUS);
            harness.primeHealthStage();
            DatacenterSimulationStepSnapshot replayed = harness.step();
            ledger.verify(replayed, harness.engine().currentTick(), tick);
            assertEquals(originalStages.get(tick - 1), harness.engine().lastTickStages(),
                    scenario.id() + ": replayed tick " + tick + " stages");
            assertSameObservables(original.get(tick - 1), replayed, scenario.id() + ": replayed tick " + tick);
        }
        assertEquals(originalAccumulatedWh, ledger.expectedAccumulatedWh(),
                energyTolerance(originalAccumulatedWh), scenario.id() + ": accumulated energy after reset");
        ledger.trace().forEach(line -> System.out.println("F05b.1 reset ledger " + scenario.id() + " " + line));
        return ledger.expectedAccumulatedWh();
    }

    @Test
    void energyLedgerFollowsTheCurrentPowerOfShorterTicks() throws IOException {
        var scenario = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected")
                .withTickDuration(SHORT_TICK);
        var harness = scenario.harness(directory);
        var ledger = new EnergyLedgerCheck(scenario.id(), SHORT_TICK);
        List<Double> publishedWatts = new ArrayList<>();
        for (int tick = 1; tick <= 4; tick++) {
            harness.primeHealthStage();
            DatacenterSimulationStepSnapshot captured = harness.step();
            assertEquals(SHORT_TICK.toSeconds() * (double) tick, captured.elapsedSeconds(), 1e-9,
                    scenario.id() + " tick " + tick + ": simulated time");
            publishedWatts.add(ledger.verify(captured, harness.engine().currentTick(), tick));
        }
        assertTrue(publishedWatts.stream().allMatch(watts -> watts > 0.0),
                scenario.id() + ": IT power must stay positive but was " + publishedWatts);

        // A ledger reusing the previous tick's power would be wrong by this much, which is orders of
        // magnitude above the slack, so the per-tick equality really distinguishes both readings.
        for (int tick = 2; tick <= publishedWatts.size(); tick++) {
            double previous = publishedWatts.get(tick - 2);
            double current = publishedWatts.get(tick - 1);
            double staleReadingErrorWh = Math.abs(current - previous) * SHORT_TICK.toSeconds() / 3600.0;
            assertTrue(staleReadingErrorWh > 1_000.0 * energyTolerance(current * SHORT_TICK.toSeconds() / 3600.0),
                    scenario.id() + " tick " + tick + ": IT power must change between steps, was "
                            + previous + " W then " + current + " W");
        }
        ledger.trace().forEach(line -> System.out.println("F05b.1 short-tick ledger " + scenario.id() + " " + line));
    }

    @Test
    void shorterTicksKeepTheLedgerConsistentAcrossReset() throws IOException {
        var scenario = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected")
                .withTickDuration(SHORT_TICK);
        double accumulatedWh = assertSameAfterReset(scenario, scenario.harness(directory));
        assertTrue(accumulatedWh > 0.0, scenario.id() + ": the replayed run must consume energy");
    }

    @Test
    void theLedgerRejectsADoubleCountedTickThatTheRemovedLowerBoundAccepted() throws IOException {
        // The removed rule only required the accumulated ledger to reach the energy of the last tick,
        // assuming a fixed 60-second step. Both assumptions are reproduced here to compare them.
        final double removedTickHours = 1.0 / 60.0;
        var scenario = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected");
        var harness = scenario.harness(directory);
        harness.primeHealthStage();
        DatacenterSimulationStepSnapshot first = harness.step();
        SimulationTick firstTick = harness.engine().currentTick();
        harness.primeHealthStage();
        DatacenterSimulationStepSnapshot second = harness.step();
        SimulationTick secondTick = harness.engine().currentTick();

        double publishedWatts = publishedItPowerWatts(second);
        double honestIncrementWh = publishedWatts * secondTick.deltaSeconds() / 3600.0;
        DatacenterSimulationStepSnapshot doubleCounted = withConsumedEnergy(second,
                second.energySnapshot().consumedEnergyWh() + honestIncrementWh);

        double removedLowerBoundWh = publishedWatts * removedTickHours;
        assertTrue(doubleCounted.energySnapshot().consumedEnergyWh() >= removedLowerBoundWh - removedLowerBoundWh * 1e-9,
                "the removed lower bound accepted the double-counted second tick: "
                        + doubleCounted.energySnapshot().consumedEnergyWh() + " Wh >= " + removedLowerBoundWh + " Wh");

        var rejecting = new EnergyLedgerCheck("negative control", scenario.tickDuration());
        rejecting.verify(first, firstTick, 1);
        AssertionError rejected = assertThrows(AssertionError.class,
                () -> rejecting.verify(doubleCounted, secondTick, 2),
                "the per-tick equality must reject a double-counted tick");
        assertTrue(rejected.getMessage().contains("increment Wh"), rejected.getMessage());

        var accepting = new EnergyLedgerCheck("negative control", scenario.tickDuration());
        accepting.verify(first, firstTick, 1);
        assertDoesNotThrow(() -> accepting.verify(second, secondTick, 2),
                "the honest capture of the same tick still passes");
    }

    /** Returns a copy of the capture whose accumulated IT energy is replaced. */
    private static DatacenterSimulationStepSnapshot withConsumedEnergy(
            DatacenterSimulationStepSnapshot snapshot, double consumedEnergyWh) {
        var energy = snapshot.energySnapshot();
        return new DatacenterSimulationStepSnapshot(
                new EnergyConsumptionSnapshot(energy.tickIndex(), energy.elapsedSeconds(),
                        energy.totalItPowerWatts(), consumedEnergyWh, energy.servers()),
                snapshot.temperatureSnapshot(), snapshot.healthSnapshot(), snapshot.coolingSnapshot(),
                snapshot.operationalSnapshot(), snapshot.coupledThermalSnapshot());
    }

    @Test
    void coupledRouteReadsTheRoomControlsItOwnsAndCapturesCoolingOnce() throws IOException {
        var scenario = CompositionScenario.named("POWER-coupled-SERVER-unprotected");
        var operated = scenario.harness(directory);
        var untouched = scenario.harness(directory);
        List<String> roomUnits = operated.composition().coolingSystem().configuration().units().stream()
                .map(unit -> unit.code()).toList();
        assertFalse(roomUnits.isEmpty());
        assertTrue(operated.composition().rackCoolingSystem().isPresent(), "the coupled owner exposes its rack controls");

        operated.primeHealthStage();
        untouched.primeHealthStage();
        DatacenterSimulationStepSnapshot before = operated.step();
        DatacenterSimulationStepSnapshot reference = untouched.step();
        // The fixture starts with every room unit off and one integrated rack unit on.
        assertTrue(before.coolingSnapshot().orElseThrow().units().stream().noneMatch(CoolingUnitSnapshot::enabled));
        double rackOnlyCoolingWatts = before.operationalSnapshot().coolingPowerWatts();
        assertEquals(1_000.0, rackOnlyCoolingWatts, 1e-9, "one integrated unit of 1 kW");
        assertEquals(reference.operationalSnapshot().roomAirTemperatureCelsius(),
                before.operationalSnapshot().roomAirTemperatureCelsius(), 0.0, "both compositions start identical");

        roomUnits.forEach(code -> operated.composition().coolingSystem().setEnabled(code, true));
        assertTrue(before.coolingSnapshot().orElseThrow().units().stream().noneMatch(CoolingUnitSnapshot::enabled),
                "an operator command never rewrites an earlier capture");

        operated.primeHealthStage();
        untouched.primeHealthStage();
        DatacenterSimulationStepSnapshot after = operated.step();
        DatacenterSimulationStepSnapshot stillOff = untouched.step();
        assertTrue(after.coolingSnapshot().orElseThrow().units().stream().allMatch(CoolingUnitSnapshot::enabled),
                "the coupled owner reads the controls it was given");
        double roomElectricalWatts = after.coolingSnapshot().orElseThrow().units().stream()
                .mapToDouble(CoolingUnitSnapshot::currentElectricalPowerWatts).sum();
        assertTrue(roomElectricalWatts > 0, "enabled room units report electrical load");
        assertEquals(rackOnlyCoolingWatts + roomElectricalWatts,
                after.operationalSnapshot().coolingPowerWatts(), 1e-6, "room and rack load are added once");
        assertTrue(after.operationalSnapshot().roomAirTemperatureCelsius()
                        < stillOff.operationalSnapshot().roomAirTemperatureCelsius(),
                "the change reaches the thermal solution on the tick after the command");
        assertEquals(1, operated.engine().lastTickEffects().stream().filter(StageEffects::coolingCapture).count(),
                "cooling is produced by a single stage, never twice per tick");
    }

    @ParameterizedTest(name = "granularity {0}")
    @ValueSource(strings = {"SERVER", "RACK"})
    void powerDrivenPublishesTheConfiguredGranularityThroughTheSameStages(String granularity) throws IOException {
        var scenario = CompositionScenario.named("POWER-legacy-SERVER-unprotected")
                .withPowerInputGranularity(PowerInputGranularity.valueOf(granularity));
        var harness = scenario.harness(directory);
        harness.primeHealthStage();
        var first = harness.step();
        assertEquals(scenario.expectedStages(), harness.engine().lastTickStages(), granularity);
        assertEquals(scenario.expectedSystemCount(), harness.engine().systemCount(), granularity);
        assertTrue(first.energySnapshot().totalItPowerWatts() > 0, granularity);
        var ledger = new EnergyLedgerCheck("power-driven " + granularity, scenario.tickDuration());
        ledger.verify(first, harness.engine().currentTick(), 1);
        harness.primeHealthStage();
        ledger.verify(harness.step(), harness.engine().currentTick(), 2);
    }

    @Test
    void utilizationDrivenIgnoresThePowerInputGranularity() throws IOException {
        var byServer = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected").harness(directory);
        var byRack = CompositionScenario.named("UTILIZATION-legacy-RACK-unprotected").harness(directory);
        for (int tick = 1; tick <= 3; tick++) {
            byServer.primeHealthStage();
            byRack.primeHealthStage();
            assertSameObservables(byServer.step(), byRack.step(), "utilization-driven tick " + tick);
        }
    }

    @Test
    void temperatureDrivenRejectsTheCoupledRoomWithoutRegisteringAnySystem() throws IOException {
        var definition = CompositionScenario.load(directory, "temperature-driven-coupled", root -> {
            root.put("dataInputMode", "TEMPERATURE_DRIVEN");
            // Dedicated rack cooling is rejected earlier, when the model is built.
            root.remove("rackCooling");
        });
        var datacenter = new DatacenterFactory().create(definition);
        var engine = new SimulationEngine(new SimulationClock(CompositionScenario.defaultTickDuration()));

        var rejected = assertThrows(IllegalArgumentException.class, () -> new DatacenterSimulationCompositionFactory()
                .register(engine, definition, datacenter, null, null, CompositionScenario.SILENT_HEALTH));
        assertTrue(rejected.getMessage().contains("TEMPERATURE_DRIVEN"), rejected.getMessage());
        assertEquals(0, engine.systemCount(), "a rejected configuration leaves the engine untouched");
    }

    @Test
    void temperatureDrivenStillRejectsDedicatedRackCoolingWhenTheModelIsBuilt() throws IOException {
        var definition = CompositionScenario.load(directory, "temperature-driven-rack-cooling",
                root -> root.put("dataInputMode", "TEMPERATURE_DRIVEN"));
        var rejected = assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterFactory().create(definition));
        assertTrue(rejected.getMessage().contains("rackCooling does not support TEMPERATURE_DRIVEN"),
                rejected.getMessage());
    }

    @Test
    void incompatibleInputsAreRejectedBeforeRegisteringAnySystem() throws IOException {
        var utilization = CompositionScenario.named("UTILIZATION-legacy-SERVER-unprotected").definition(directory);
        var power = CompositionScenario.named("POWER-legacy-SERVER-unprotected").definition(directory);
        var withoutCooling = CompositionScenario.load(directory, "without-cooling", root -> {
            root.remove("cooling");
            root.remove("roomAirTemperature");
            root.remove("rackCooling");
        });
        var factory = new DatacenterSimulationCompositionFactory();

        assertEquals(0, assertRejected(utilization, engine -> factory.register(engine, utilization,
                new DatacenterFactory().create(utilization), null, null, CompositionScenario.SILENT_HEALTH),
                NullPointerException.class, "workloadSource"));
        assertEquals(0, assertRejected(power, engine -> factory.register(engine, power,
                new DatacenterFactory().create(power), null, null, CompositionScenario.SILENT_HEALTH),
                NullPointerException.class, "serverPowerInputSource"));
        assertEquals(0, assertRejected(withoutCooling, engine -> factory.register(engine, withoutCooling,
                new DatacenterFactory().create(withoutCooling), new ConstantWorkloadSource(0.5), null,
                CompositionScenario.SILENT_HEALTH),
                IllegalArgumentException.class, "cooling configuration"));
        assertEquals(0, assertRejected(utilization, engine -> factory.register(engine, utilization,
                new DatacenterFactory().create(utilization), new ConstantWorkloadSource(0.5), null, null),
                NullPointerException.class, "healthOptions"));

        var engine = new SimulationEngine(new SimulationClock(CompositionScenario.defaultTickDuration()));
        assertThrows(NullPointerException.class, () -> factory.register(null, utilization,
                new DatacenterFactory().create(utilization), new ConstantWorkloadSource(0.5), null,
                CompositionScenario.SILENT_HEALTH));
        assertThrows(NullPointerException.class, () -> factory.register(engine, utilization, null,
                new ConstantWorkloadSource(0.5), null, CompositionScenario.SILENT_HEALTH));
        assertEquals(0, engine.systemCount());
    }

    @Test
    void anExternalCoolingStageIsRejectedTogetherWithTheCoupledRoom() throws IOException {
        var definition = CompositionScenario.named("UTILIZATION-coupled-SERVER-unprotected").definition(directory);
        var datacenter = new DatacenterFactory().create(definition);
        var options = new TemperatureSystemOptionsFactory().create(definition);
        var cooling = new CoolingSystem(new CoolingConfigurationFactory().create(definition, datacenter).orElseThrow());
        var reference = new CoolingSnapshotTemperatureReferenceProvider(cooling.configuration());
        var temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel(), reference);
        CoupledRoomTemperatureSystem coupled = new CoupledRoomTemperatureSystemFactory()
                .create(definition, datacenter, temperatures, Optional.of(cooling)).orElseThrow();
        var stage = new DatacenterSimulationComposition.CoolingCoordinationStage(new CoolingSnapshotCoordinator(
                new DatacenterCoolingTickInputProvider(datacenter), cooling, reference), cooling);

        var rejected = assertThrows(IllegalArgumentException.class, () -> new DatacenterInputPipelineFactory()
                .createInputSystems(definition, datacenter, temperatures, options, new ConstantWorkloadSource(0.5),
                        null, coupled, stage));
        assertTrue(rejected.getMessage().contains("already captures cooling"), rejected.getMessage());
    }

    /** Runs a rejected registration on a fresh engine and returns how many systems it registered. */
    private static int assertRejected(DatacenterDefinition definition,
                                      java.util.function.Consumer<SimulationEngine> registration,
                                      Class<? extends RuntimeException> expected, String messageFragment) {
        var engine = new SimulationEngine(new SimulationClock(CompositionScenario.defaultTickDuration()));
        var failure = assertThrows(expected, () -> registration.accept(engine), definition.name());
        assertTrue(failure.getMessage() != null && failure.getMessage().contains(messageFragment),
                "expected a message mentioning " + messageFragment + " but was " + failure.getMessage());
        return engine.systemCount();
    }

    /** Minimal harness over the independent reference assembly. */
    private record Reference(
            Datacenter datacenter,
            TemperatureSystem temperatures,
            CompositionStageProbe engine,
            DatacenterSimulationHistoryRecorder recorder
    ) {

        DatacenterSimulationStepSnapshot step() {
            return recorder.record(engine.step());
        }

        void primeHealthStage() {
            CompositionScenario.primeHealthStage(datacenter);
        }

        void primeTemperatures(double celsius) {
            CompositionScenario.primeTemperatures(datacenter, temperatures, celsius);
        }
    }

    /**
     * Assembles the systems in the order the UI assembled them, without the new composition.
     *
     * <p>Written from the documented contract rather than delegating to the composition, so
     * comparing both assemblies tick by tick is independent evidence that the centralization
     * preserved the tick.</p>
     */
    private Reference referenceHarness(DatacenterDefinition definition) {
        Datacenter datacenter = new DatacenterFactory().create(definition);
        var options = new TemperatureSystemOptionsFactory().create(definition);
        var cooling = new CoolingSystem(new CoolingConfigurationFactory().create(definition, datacenter).orElseThrow());
        var reference = new CoolingSnapshotTemperatureReferenceProvider(cooling.configuration());
        var temperatures = new TemperatureSystem(datacenter, options, new SimpleServerTemperatureModel(), reference);
        var engine = new CompositionStageProbe(new SimulationClock(CompositionScenario.defaultTickDuration()), datacenter);
        Optional<CoupledRoomTemperatureSystem> coupled = new CoupledRoomTemperatureSystemFactory()
                .create(definition, datacenter, temperatures, Optional.of(cooling));
        var workload = CompositionScenario.workloadSource(definition);
        var power = CompositionScenario.powerInputSource(definition, datacenter);
        var health = new ServerHealthSystem(datacenter, temperatures, CompositionScenario.SILENT_HEALTH);
        var energy = new EnergyConsumptionSystem(datacenter);
        var stage = new DatacenterSimulationComposition.CoolingCoordinationStage(new CoolingSnapshotCoordinator(
                new DatacenterCoolingTickInputProvider(datacenter), cooling, reference), cooling);
        if (coupled.isPresent()) {
            new DatacenterInputPipelineFactory().registerInputSystems(engine, definition, datacenter, temperatures,
                    options, workload, power, coupled.orElseThrow());
        } else {
            if (definition.dataInputMode() != DatacenterDataInputMode.TEMPERATURE_DRIVEN
                    && datacenter.getServers().stream().anyMatch(server -> server.getConfig().thermalProtection() != null
                    && server.getConfig().thermalProtection().enabled()))
                engine.register(new ServerThermalProtectionSystem(datacenter, temperatures));
            switch (definition.dataInputMode()) {
                case UTILIZATION_DRIVEN -> {
                    engine.register(new WorkloadSystem(datacenter, workload));
                    engine.register(new PowerConsumptionSystem(datacenter));
                }
                case POWER_DRIVEN -> engine.register(new PowerInputSystem(datacenter, power));
                case TEMPERATURE_DRIVEN -> engine.register(new RackTemperatureInputSystem(datacenter, temperatures,
                        new TemperatureInputSourceFactory().create(definition), options));
            }
            engine.register(stage);
            // Observed temperatures must never be overwritten by a power-based update.
            if (definition.dataInputMode() != DatacenterDataInputMode.TEMPERATURE_DRIVEN) engine.register(temperatures);
        }
        engine.register(health);
        engine.register(energy);
        Supplier<Optional<CoolingSnapshot>> coolingCapture =
                coupled.isPresent() ? coupled.orElseThrow()::lastCoolingSnapshot : stage::lastSnapshot;
        Supplier<Optional<CoupledRoomThermalSnapshot>> thermalCapture =
                () -> coupled.flatMap(CoupledRoomTemperatureSystem::lastSnapshot);
        engine.observeTemperatures(temperatures);
        engine.observeCoolingCapture(coolingCapture);
        engine.observeAccumulatedEnergy(energy::getConsumedEnergyWh);
        var recorder = new DatacenterSimulationHistoryRecorder(
                new EnergyConsumptionSnapshotProvider(datacenter, energy),
                new TemperatureSnapshotProvider(datacenter, temperatures, options),
                new HealthSnapshotProvider(datacenter, health, temperatures),
                new DatacenterOperationalSnapshotProvider(datacenter, referenceServerGroups(definition, datacenter)),
                coolingCapture, new DatacenterSimulationHistory(), Optional.empty(), thermalCapture);
        return new Reference(datacenter, temperatures, engine, recorder);
    }

    private static List<ServerGroupDefinition> referenceServerGroups(
            DatacenterDefinition definition, Datacenter datacenter) {
        var aisles = definition.layout().hotAisles();
        if (aisles == null) return List.of();
        return aisles.stream().map(aisle -> new ServerGroupDefinition(aisle.code(),
                datacenter.getServers().stream().map(Server::getLocation)
                        .filter(location -> aisle.columns().contains(location.column()))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()))).toList();
    }

    /** Returns the absolute slack admitted for a comparison of the given magnitude. */
    private static double energyTolerance(double magnitude) {
        return ENERGY_ABSOLUTE_TOLERANCE_WH + ENERGY_RELATIVE_TOLERANCE * Math.abs(magnitude);
    }

    /** Returns the IT power the capture publishes, summed in double precision. */
    private static double publishedItPowerWatts(DatacenterSimulationStepSnapshot snapshot) {
        return snapshot.energySnapshot().servers().stream()
                .mapToDouble(ServerEnergySnapshot::currentPowerWatts).sum();
    }

    /**
     * Independent energy ledger rebuilt tick by tick from what each capture publishes.
     *
     * <p>One instance follows one simulation. For every completed tick it recomputes the expected
     * increment from the IT power that same capture publishes and the real duration of the step,
     * then compares both the increment and the accumulated total against the published ledger. The
     * expected accumulated total is the independent sum of the expected increments, never the
     * published one, so a tick counted twice cannot hide inside it.</p>
     *
     * <p>Only per-server {@code currentPowerWatts} is summed: cooling and facility power are
     * published elsewhere and are not part of the IT ledger.</p>
     */
    private static final class EnergyLedgerCheck {

        private final String context;
        private final double expectedStepSeconds;
        private final List<String> trace = new ArrayList<>();
        private double expectedAccumulatedWh;
        private double publishedAccumulatedWh;
        private double previousElapsedSeconds;

        EnergyLedgerCheck(String context, Duration configuredStep) {
            this.context = context;
            this.expectedStepSeconds = configuredStep.toSeconds() + configuredStep.toNanosPart() / 1_000_000_000.0;
        }

        /**
         * Verifies one completed tick and returns the IT power it published.
         *
         * @param snapshot capture of the completed tick
         * @param tick the tick the engine just executed, never advanced again here
         * @param expectedTickIndex index this tick must carry
         */
        double verify(DatacenterSimulationStepSnapshot snapshot, SimulationTick tick, long expectedTickIndex) {
            var energy = snapshot.energySnapshot();
            String where = context + " tick " + expectedTickIndex;
            assertEquals(expectedTickIndex, energy.tickIndex(), where + ": tick index");
            double stepSeconds = tick.deltaSeconds();
            assertTrue(stepSeconds > 0.0, where + ": step duration must be positive but was " + stepSeconds);
            assertEquals(expectedStepSeconds, stepSeconds, 0.0, where + ": step duration");
            // The duration of one step, never the accumulated simulated time.
            assertEquals(stepSeconds, energy.elapsedSeconds() - previousElapsedSeconds, 1e-9,
                    where + ": simulated time must advance by exactly one step");

            double publishedWatts = publishedItPowerWatts(snapshot);
            double expectedIncrementWh = publishedWatts * stepSeconds / 3600.0;
            double actualIncrementWh = energy.consumedEnergyWh() - publishedAccumulatedWh;
            assertEquals(expectedIncrementWh, actualIncrementWh, energyTolerance(expectedIncrementWh),
                    where + " (" + stepSeconds + " s, " + publishedWatts + " W published): increment Wh");

            expectedAccumulatedWh += expectedIncrementWh;
            assertEquals(expectedAccumulatedWh, energy.consumedEnergyWh(), energyTolerance(expectedAccumulatedWh),
                    where + " (" + stepSeconds + " s, " + publishedWatts + " W published): accumulated Wh");

            trace.add(String.format(Locale.ROOT,
                    "tick %d | %.4f W | %.1f s | increment %.9f / %.9f Wh | accumulated %.9f / %.9f Wh",
                    expectedTickIndex, publishedWatts, stepSeconds, expectedIncrementWh, actualIncrementWh,
                    expectedAccumulatedWh, energy.consumedEnergyWh()));
            publishedAccumulatedWh = energy.consumedEnergyWh();
            previousElapsedSeconds = energy.elapsedSeconds();
            return publishedWatts;
        }

        /** Returns to the state of a simulation that has not run a tick yet. */
        void restart() {
            expectedAccumulatedWh = 0.0;
            publishedAccumulatedWh = 0.0;
            previousElapsedSeconds = 0.0;
            trace.add("engine reset");
        }

        /** Returns one expected/actual line per verified tick, for diagnostics only. */
        List<String> trace() {
            return List.copyOf(trace);
        }

        /** Returns the independently accumulated expectation, in watt-hours. */
        double expectedAccumulatedWh() {
            return expectedAccumulatedWh;
        }
    }

    private static void assertSameObservables(
            DatacenterSimulationStepSnapshot expected, DatacenterSimulationStepSnapshot actual, String context) {
        assertEquals(expected.tickIndex(), actual.tickIndex(), context + ": tick");
        assertEquals(expected.elapsedSeconds(), actual.elapsedSeconds(), 0.0, context + ": elapsed seconds");
        assertEquals(expected.energySnapshot(), actual.energySnapshot(), context + ": energy");
        assertEquals(expected.temperatureSnapshot(), actual.temperatureSnapshot(), context + ": temperature");
        assertEquals(expected.healthSnapshot(), actual.healthSnapshot(), context + ": health");
        assertEquals(expected.coolingSnapshot(), actual.coolingSnapshot(), context + ": cooling");
        assertEquals(expected.operationalSnapshot(), actual.operationalSnapshot(), context + ": operational");
        assertEquals(expected.coupledThermalSnapshot(), actual.coupledThermalSnapshot(), context + ": coupled thermal");
    }
}

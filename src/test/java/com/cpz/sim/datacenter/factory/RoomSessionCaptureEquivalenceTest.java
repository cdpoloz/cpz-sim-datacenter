package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a room session captures must be what the MS05a recorder records for the same step.
 *
 * <p>The two sides are built from the same configuration and the same seed and share nothing else: two
 * models, two engines, two compositions and two sets of input sources. The reference side is the path a
 * single-room consumer already had — the composition plus
 * {@link DatacenterSimulationHistoryRecorder} — and the side under test is a session capturing its own
 * current step. Each tick is then compared field by field, with every {@code double} also in
 * hexadecimal, so a single differing bit fails the test.
 *
 * <p>The variants cover the coupled room-air route and the legacy one, the three input modes a session
 * admits, and a fractional step of 1.5 s on top of the usual whole-minute one.
 *
 * @author CPZ
 */
class RoomSessionCaptureEquivalenceTest {

    /** Seed both sides simulate with, so the two independent source sets produce the same series. */
    private static final long SEED = 20261217L;

    private static final int TICKS = 4;

    @TempDir
    Path directory;

    /** One admitted shape of a room session. */
    private record Variant(String id, DatacenterDataInputMode mode, boolean coupledRoom, Duration step) {

        @Override
        public String toString() {
            return id;
        }
    }

    private static List<Variant> variants() {
        return List.of(
                new Variant("utilization-coupled", DatacenterDataInputMode.UTILIZATION_DRIVEN, true,
                        Duration.ofMinutes(1)),
                new Variant("utilization-legacy", DatacenterDataInputMode.UTILIZATION_DRIVEN, false,
                        Duration.ofMinutes(1)),
                new Variant("utilization-coupled-1500ms", DatacenterDataInputMode.UTILIZATION_DRIVEN, true,
                        Duration.ofMillis(1500)),
                new Variant("power-coupled", DatacenterDataInputMode.POWER_DRIVEN, true,
                        Duration.ofMinutes(1)),
                new Variant("power-legacy-1500ms", DatacenterDataInputMode.POWER_DRIVEN, false,
                        Duration.ofMillis(1500)),
                new Variant("temperature-legacy", DatacenterDataInputMode.TEMPERATURE_DRIVEN, false,
                        Duration.ofMillis(1500)));
    }

    @Test
    void shouldCaptureWhatTheRecorderRecordsOnEveryAdmittedShape() throws IOException {
        for (Variant variant : variants()) compareVariant(variant);
    }

    private void compareVariant(Variant variant) throws IOException {
        DatacenterDefinition definition = definitionFor(variant);
        RoomScopedDatacenterDefinition room = new RoomScopedDatacenterDefinition(definition);

        // Reference: the single-room path, with its own model, engine, composition and sources.
        Datacenter referenceModel = new DatacenterFactory().create(definition);
        RoomInputSources referenceSources =
                new RoomInputSourceFactory().create(room, referenceModel, SEED);
        SimulationEngine referenceEngine = new SimulationEngine(new SimulationClock(variant.step()));
        DatacenterSimulationComposition referenceComposition = new DatacenterSimulationCompositionFactory()
                .register(referenceEngine, definition, referenceModel, referenceSources.workloadSource(),
                        referenceSources.serverPowerInputSource());
        DatacenterSimulationHistoryRecorder recorder =
                CompositionScenario.recorder(definition, referenceModel, referenceComposition);

        // Under test: a session, with its own model, engine, composition and sources.
        Datacenter sessionModel = new DatacenterFactory().create(definition);
        RoomInputSources sessionSources = new RoomInputSourceFactory().create(room, sessionModel, SEED);
        RoomSimulationSession session = new RoomSimulationSession(room, sessionModel, variant.step(),
                sessionSources.workloadSource(), sessionSources.serverPowerInputSource());

        assertNotSame(referenceModel, sessionModel, variant.id());
        assertNotSame(referenceComposition, session.composition(), variant.id());
        // Only the source the mode requires exists, and the two sides never share it.
        assertEquals(variant.mode() == DatacenterDataInputMode.UTILIZATION_DRIVEN,
                referenceSources.workloadSource() != null, variant.id());
        assertEquals(variant.mode() == DatacenterDataInputMode.POWER_DRIVEN,
                referenceSources.serverPowerInputSource() != null, variant.id());
        if (referenceSources.workloadSource() != null)
            assertNotSame(referenceSources.workloadSource(), sessionSources.workloadSource(), variant.id());
        if (referenceSources.serverPowerInputSource() != null)
            assertNotSame(referenceSources.serverPowerInputSource(),
                    sessionSources.serverPowerInputSource(), variant.id());

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = variant.id() + " at tick " + tick;

            // The two clocks are independent: advancing one side leaves the other exactly where it was.
            SimulationTick sessionClockBefore = session.currentTick();
            SimulationTick referenceTick = referenceEngine.step();
            assertEquals(sessionClockBefore, session.currentTick(),
                    "the session must not follow the reference engine, " + where);
            DatacenterSimulationStepSnapshot recorded = recorder.record(referenceTick);

            SimulationTick referenceClockBefore = referenceEngine.currentTick();
            SimulationTick sessionTick = session.step();
            assertEquals(referenceClockBefore, referenceEngine.currentTick(),
                    "the reference engine must not follow the session, " + where);
            DatacenterSimulationStepSnapshot captured = session.captureCurrentStep();

            assertEquals(referenceTick, sessionTick, where);
            assertEquals(StepSnapshotDump.of(recorded), StepSnapshotDump.of(captured), where);
            assertEquals(recorded, captured, where);
            assertCoversTheWholeStep(definition, captured, variant, tick);
        }

        // Capturing left the session exactly where the recorder's own path left the reference.
        assertEquals(referenceEngine.currentTick(), session.currentTick(), variant.id());
        assertEquals(recorder.history().size(), TICKS, variant.id());
    }

    /** Checks the parts a dump would also compare, stated explicitly so a failure names them. */
    private static void assertCoversTheWholeStep(DatacenterDefinition definition,
            DatacenterSimulationStepSnapshot captured, Variant variant, int tick) {
        String where = variant.id() + " at tick " + tick;
        assertEquals(tick, (int) captured.tickIndex(), where);
        assertEquals(variant.step().toMillis() * tick / 1000.0, captured.elapsedSeconds(), where);
        assertEquals(captured.tickIndex(), captured.energySnapshot().tickIndex(), where);
        assertEquals(captured.tickIndex(), captured.temperatureSnapshot().tickIndex(), where);
        assertEquals(captured.tickIndex(), captured.healthSnapshot().tickIndex(), where);

        Set<String> declaredAisles = definition.layout().hotAisles().stream()
                .map(HotAisleDefinition::code).collect(java.util.stream.Collectors.toUnmodifiableSet());
        assertEquals(declaredAisles, captured.operationalSnapshot().serverGroups().keySet(), where);
        assertEquals(definition.servers().size(), captured.energySnapshot().servers().size(), where);
        assertEquals(definition.layout().racks().size(), captured.operationalSnapshot().racks().size(), where);

        assertTrue(captured.hasCoolingSnapshot(), where);
        assertEquals(variant.coupledRoom(), captured.coupledThermalSnapshot().isPresent(), where);
        assertEquals(variant.coupledRoom(), captured.hasRackCoolingSnapshot(), where);
        assertEquals(variant.coupledRoom(), captured.facilityEnergySnapshot().isPresent(), where);
        assertEquals(variant.coupledRoom(), captured.operationalSnapshot().roomAirSnapshot().isPresent(), where);
    }

    private DatacenterDefinition definitionFor(Variant variant) throws IOException {
        return CompositionScenario.load(directory, variant.id(), root -> {
            root.put("dataInputMode", variant.mode().name());
            root.put("powerInputGranularity", "SERVER");
            root.put("temperatureInputGranularity", "RACK");
            if (!variant.coupledRoom()) {
                root.remove("roomAirTemperature");
                root.remove("rackCooling");
            }
        });
    }
}

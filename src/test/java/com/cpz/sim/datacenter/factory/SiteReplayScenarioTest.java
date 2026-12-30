package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E03 to E06 of the catalogue, run against the independent oracle rather than against themselves.
 *
 * <p>What a replaying run does at every tick is checked here one tick at a time: which room is
 * which, where the clocks stand, which observation answered, how old it was, which series was
 * authoritative, what an offline server consumed, what came out, what the trace says and what the
 * history kept. The expected selections come from {@link ReplaySelectionOracle}, which never calls
 * the selector it is used to check.
 *
 * <p>The grid is deliberately exercised with a step other than one second. With {@code Δ = 1 s} the
 * instant a point asks for, {@code S + (k-1)·Δ}, and the elapsed time of its engine, {@code k·Δ},
 * are one second apart and both are whole seconds, so a run that confused them would still select
 * plausible-looking samples. With {@code Δ = 5 s} the two are five seconds apart and the confusion
 * selects a different observation, which is what makes the check worth making.
 *
 * @author CPZ
 */
class SiteReplayScenarioTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");

    // ------------------------------------------------------------------ helpers

    /** One replayed room: a composition-ready declaration and a real workbook beside it. */
    private record Replayed(DatacenterDefinition definition, Path workbook,
            ReplayRoomSource source, double base, List<Integer> offsets, Duration hold) {

        RoomCode code() {
            return new RoomCode(definition.layout().room().code());
        }
    }

    private Replayed replayed(String code, DatacenterDataInputMode mode, double base,
            List<Integer> offsets, Duration hold, Instant coverageEnd) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code, mode);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code, base,
                offsets, START, coverageEnd, rows -> { });
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Replayed(definition, workbook, new ReplayRoomSource(mode, workbook,
                new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"), hold),
                base, offsets, hold);
    }

    private static DatacenterSiteDefinition site(List<DatacenterDefinition> rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static SiteDatasetPlan plan(List<Replayed> rooms, Instant start, int points,
            Duration step) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Replayed room : rooms)
            entries.add(new SiteDatasetPlan.RoomEntry(room.code(), room.source()));
        return SiteDatasetPlan.of(start, points, step, entries);
    }

    private static DatacenterSiteCoordinator coordinator(List<Replayed> rooms, Instant start,
            int points, Duration step) {
        return new DatacenterSiteCoordinator(
                site(rooms.stream().map(Replayed::definition).toList()), step,
                RoomSeedPolicy.of(SEED), plan(rooms, start, points, step));
    }

    // ------------------------------------------------------------------ E04, tick by tick

    /**
     * E04: the two cadences of the external scenario, in both mode orders, checked every tick.
     *
     * <p>Every assertion of the loop compares against the oracle or against the room's own
     * declaration, never against the other room and never against a second run.
     */
    @ParameterizedTest
    @CsvSource({"POWER_DRIVEN, UTILIZATION_DRIVEN", "UTILIZATION_DRIVEN, POWER_DRIVEN"})
    void everyTickOfTwoCadencesAgreesWithTheIndependentOracle(DatacenterDataInputMode first,
            DatacenterDataInputMode second) throws IOException {
        Instant coverageEnd = START.plusSeconds(12);
        Replayed one = replayed("ROOM-01", first, 20, ScenarioCatalog.OFFSETS_3S,
                ScenarioCatalog.HOLD_3S, coverageEnd);
        Replayed two = replayed("ROOM-02", second, 55, ScenarioCatalog.OFFSETS_2S,
                ScenarioCatalog.HOLD_2S, coverageEnd);
        List<ReplaySelectionOracle.Point> expectedOne = ReplaySelectionOracle.resolve(
                one.offsets(), one.hold(), START, coverageEnd, START, 12, Duration.ofSeconds(1));
        List<ReplaySelectionOracle.Point> expectedTwo = ReplaySelectionOracle.resolve(
                two.offsets(), two.hold(), START, coverageEnd, START, 12, Duration.ofSeconds(1));
        assertTrue(ReplaySelectionOracle.fullyCovered(expectedOne));
        assertTrue(ReplaySelectionOracle.fullyCovered(expectedTwo));

        try (DatacenterSiteCoordinator site = coordinator(List.of(one, two), START, 12,
                Duration.ofSeconds(1))) {
            // No snapshot of tick zero, and the site is at rest.
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertTrue(site.lastSnapshot().isEmpty());
            assertEquals(0L, site.lastCompletedTick().index());

            for (int point = 1; point <= 12; point++) {
                SimulationTick tick = site.step();

                // Clocks and sequence: the engine stands at k·Δ, one step past the last point.
                assertEquals(point, tick.index(), "tick index");
                assertEquals(Duration.ofSeconds(point), tick.elapsedTime(), "engine at k·Δ");
                assertEquals(Duration.ofSeconds(1), tick.deltaTime());
                assertEquals(point, site.lastCompletedTick().index());

                // Identity: each room answers from its own series, under its own code.
                assertSelection(site, ROOM_01, point, expectedOne.get(point - 1), one,
                        first, "ROOM-01");
                assertSelection(site, ROOM_02, point, expectedTwo.get(point - 1), two,
                        second, "ROOM-02");

                // The two rooms are out of step with each other, which one room never shows.
                assertEquals(point, site.lastSnapshot().orElseThrow().tick().index());
                assertEquals(2, site.lastSnapshot().orElseThrow().rooms().size());
            }

            // The end is exact, and asking again changes nothing and writes no diagnosis.
            assertTrue(site.planCompleted());
            assertEndIsStable(site, 12);
        }
    }

    /** Checks one room at one point against the oracle and against its own declaration. */
    private static void assertSelection(DatacenterSiteCoordinator site, RoomCode room, int point,
            ReplaySelectionOracle.Point expected, Replayed declared, DatacenterDataInputMode mode,
            String where) {
        SiteDatasetTrace trace = site.trace(room, SHARED, point).orElseThrow(
                () -> new AssertionError(where + " has no trace at point " + point));

        // What was asked for, what answered it, and how old it was.
        assertEquals(expected.requestedUtc(), trace.requestedUtc(), where + " query at " + point);
        assertEquals(expected.sourceUtc(START), trace.sourceUtc(), where + " source at " + point);
        assertEquals(Duration.ofSeconds(expected.ageSeconds().orElseThrow()), trace.age(),
                where + " age at " + point);

        // Authority: the metric the mode replays, and the recorded value of that metric.
        String metric = mode == DatacenterDataInputMode.UTILIZATION_DRIVEN
                ? "utilizationFraction" : "electricalPowerWatts";
        assertEquals(metric, trace.metric(), where + " authoritative metric");
        int sampleIndex = declared.offsets().indexOf(expected.sourceOffsetSeconds().orElseThrow());
        double utilization = ReferenceArithmetic.recordedUtilization(declared.base(), 0, sampleIndex);
        double watts = ReferenceArithmetic.recordedWatts(100.0, 300.0, utilization);
        assertEquals(utilization, trace.observation().number("utilizationFraction"), 1e-12,
                where + " recorded fraction at " + point);
        assertEquals(watts, trace.observation().number("electricalPowerWatts"), 1e-9,
                where + " recorded power at " + point);

        // The consumed value is the recorded one of the authoritative series, not a result.
        assertTrue(trace.consumed().isPresent(), where + " consumed at " + point);
        assertEquals(mode == DatacenterDataInputMode.UTILIZATION_DRIVEN ? utilization : watts,
                trace.consumed().orElseThrow(), 1e-9, where + " consumed value at " + point);

        // An online server produces something; the result is not the observation.
        assertEquals(HardwareStatus.OK, trace.status(), where + " status");
        assertTrue(trace.resultPowerWatts() > 0.0, where + " result power");
        if (mode == DatacenterDataInputMode.UTILIZATION_DRIVEN)
            assertNotEquals(watts, trace.resultPowerWatts(),
                    where + " the model must not hand back the recorded power as its result");
    }

    /** After the last point: still ACTIVE, nothing moves, no diagnosis, reads change nothing. */
    private static void assertEndIsStable(DatacenterSiteCoordinator site, int points) {
        DatacenterSiteSnapshot last = site.lastSnapshot().orElseThrow();
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThrows(IllegalStateException.class, site::step, "attempt " + attempt);
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
            assertEquals(points, site.lastCompletedTick().index());
            assertSame(last, site.lastSnapshot().orElseThrow());
            assertTrue(site.lastFailure().isEmpty(), "a refusal is not an attempt");
            assertTrue(site.lastRestartFailure().isEmpty());
            assertTrue(site.lastOperationFailure().isEmpty());
        }
        // Reading does not advance either.
        site.history().siteSeries(SiteHistoryQuery.between(1, points));
        site.trace(ROOM_01, SHARED, 1);
        assertEquals(points, site.lastCompletedTick().index());
        assertSame(last, site.lastSnapshot().orElseThrow());
    }

    // ------------------------------------------------------------------ a step other than 1 s

    /**
     * The grid's question and the engine's clock are five seconds apart, and the run uses the first.
     *
     * <p>Samples every five seconds and a grid of five seconds: point {@code k} asks for
     * {@code S + (k-1)·5 s} and must select the sample of that exact instant. A run that asked at
     * {@code k·5 s} instead would select the <b>next</b> sample at every point, and the last point
     * would fall outside the coverage altogether. The recorded fractions of consecutive samples
     * differ by {@code 0.03}, so the substitution changes the number and not merely the label.
     */
    @Test
    void aStepOtherThanOneSecondSeparatesTheQueryFromTheEngineClock() throws IOException {
        Duration step = Duration.ofSeconds(5);
        List<Integer> offsets = List.of(0, 5, 10, 15);
        Duration hold = Duration.ofSeconds(6);
        Instant coverageEnd = START.plusSeconds(20);
        Replayed room = replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20,
                offsets, hold, coverageEnd);
        List<ReplaySelectionOracle.Point> expected = ReplaySelectionOracle.resolve(offsets, hold,
                START, coverageEnd, START, 4, step);

        try (DatacenterSiteCoordinator site = coordinator(List.of(room), START, 4, step)) {
            for (int point = 1; point <= 4; point++) {
                SimulationTick tick = site.step();
                SiteDatasetTrace trace = site.trace(ROOM_01, SHARED, point).orElseThrow();

                // The question: S + (k-1)·Δ, and an exact hit selects that very sample.
                assertEquals(START.plusSeconds(5L * (point - 1)), trace.requestedUtc());
                assertEquals(expected.get(point - 1).sourceUtc(START), trace.sourceUtc());
                assertEquals(trace.requestedUtc(), trace.sourceUtc(), "an exact hit at point " + point);
                assertEquals(Duration.ZERO, trace.age());

                // The engine: k·Δ, five seconds past the question, and never the other way round.
                assertEquals(Duration.ofSeconds(5L * point), tick.elapsedTime());
                assertNotEquals(START.plus(tick.elapsedTime()), trace.requestedUtc(),
                        "the two clocks must not coincide at point " + point);

                // And the value is the one of that sample, not of the next.
                assertEquals(ReferenceArithmetic.recordedUtilization(20, 0, point - 1),
                        trace.consumed().orElseThrow(), 1e-12, "point " + point);
            }
            assertTrue(site.planCompleted());
            assertEndIsStable(site, 4);
        }
    }

    // ------------------------------------------------------------------ plan sizes

    /** A plan of one point finishes after exactly one confirmation and then refuses for good. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 12})
    void aPlanFinishesAtItsLastPointAndRefusesEveryTimeAfterwards(int points) throws IOException {
        Replayed room = replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20,
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START.plusSeconds(12));
        try (DatacenterSiteCoordinator site = coordinator(List.of(room), START, points,
                Duration.ofSeconds(1))) {
            for (int point = 1; point <= points; point++) {
                assertFalse(site.planCompleted(), "not finished before point " + point);
                assertEquals(point, site.step().index());
            }
            assertTrue(site.planCompleted());
            assertEquals(points, site.lastCompletedTick().index());
            assertEndIsStable(site, points);

            // The trace of the last point is there; of one past it, there is nothing to answer with.
            assertTrue(site.trace(ROOM_01, SHARED, points).isPresent());
            assertTrue(site.trace(ROOM_01, SHARED, points + 1L).isEmpty());
        }
    }

    // ------------------------------------------------------------------ references and restart

    /**
     * A trace taken early stays what it was, however far the run goes and whatever a restart does.
     *
     * <p>Two different obligations: a value already handed out never changes, and a restart opens a
     * run that has nothing to say about the ticks of the one before it.
     */
    @Test
    void anOldTraceKeepsItsValueAfterMoreTicksAndAfterARestart() throws IOException {
        Replayed room = replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20,
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START.plusSeconds(12));
        try (DatacenterSiteCoordinator site = coordinator(List.of(room), START, 12,
                Duration.ofSeconds(1))) {
            site.step();
            SiteDatasetTrace early = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            DatacenterSiteSnapshot firstSnapshot = site.lastSnapshot().orElseThrow();
            String firstDump = StepSnapshotDump.of(firstSnapshot.findRoom(ROOM_01).orElseThrow());

            for (int point = 2; point <= 12; point++) site.step();

            // The reference held since tick 1 is unchanged, and so is the one the history keeps.
            assertEquals(early, site.trace(ROOM_01, SHARED, 1).orElseThrow());
            assertEquals(START, early.requestedUtc());
            assertEquals(firstDump, StepSnapshotDump.of(firstSnapshot.findRoom(ROOM_01).orElseThrow()),
                    "a published capture is immutable");
            assertEquals(12, site.history().fullSize());

            site.restart();
            // A new run: no snapshot, no tick, and nothing to say about the previous run's ticks.
            assertEquals(0L, site.lastCompletedTick().index());
            assertTrue(site.lastSnapshot().isEmpty());
            assertTrue(site.trace(ROOM_01, SHARED, 1).isEmpty(), "the new run has no tick 1 yet");
            assertEquals(0, site.history().fullSize());

            // The value handed out before the restart is still the value it was.
            assertEquals(START, early.requestedUtc());
            assertEquals(firstDump, StepSnapshotDump.of(firstSnapshot.findRoom(ROOM_01).orElseThrow()),
                    "a restart does not reach into what was already handed out");

            // The rebuilt run asks for S again and reproduces the same first tick.
            site.step();
            SiteDatasetTrace again = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            assertEquals(early.requestedUtc(), again.requestedUtc());
            assertEquals(early.sourceUtc(), again.sourceUtc());
            assertEquals(early.consumed(), again.consumed());
            assertEquals(firstDump, StepSnapshotDump.of(
                    site.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow()),
                    "same definition and same seeds give the same first tick");
        }
    }

    // ------------------------------------------------------------------ E06, every admitted mode

    /**
     * E06: a plan that mixes replayed and generated rooms of every admitted kind.
     *
     * <p>Two replayed rooms in the two electrical modes, one generated room with {@code RACK} power
     * granularity, and two temperature-driven rooms with {@code RACK} and {@code AISLE} granularity.
     * The last three are exactly the shapes a plan may <b>not</b> replay, which is why they are in
     * the same run as generated rooms: the point is that one plan carries both kinds at once.
     */
    @Test
    void onePlanCarriesEveryAdmittedModeAtOnce() throws IOException {
        Instant coverageEnd = START.plusSeconds(12);
        Replayed replayUtilization = replayed("ROOM-RU",
                DatacenterDataInputMode.UTILIZATION_DRIVEN, 20, ScenarioCatalog.OFFSETS_3S,
                ScenarioCatalog.HOLD_3S, coverageEnd);
        Replayed replayPower = replayed("ROOM-RP", DatacenterDataInputMode.POWER_DRIVEN, 30,
                ScenarioCatalog.OFFSETS_2S, ScenarioCatalog.HOLD_2S, coverageEnd);

        DatacenterDefinition rackPower = SiteDatasetFixtures.compositionRoom("ROOM-SR",
                DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                TemperatureInputGranularity.RACK);
        DatacenterDefinition temperatureRack = SiteDatasetFixtures.compositionRoom("ROOM-ST",
                DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK);
        DatacenterDefinition temperatureAisle = SiteDatasetFixtures.compositionRoom("ROOM-SA",
                DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.AISLE);

        DatacenterSiteDefinition site = site(List.of(replayUtilization.definition(),
                replayPower.definition(), rackPower, temperatureRack, temperatureAisle));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 6, Duration.ofSeconds(1), List.of(
                new SiteDatasetPlan.RoomEntry(replayUtilization.code(), replayUtilization.source()),
                new SiteDatasetPlan.RoomEntry(replayPower.code(), replayPower.source()),
                new SiteDatasetPlan.RoomEntry(new RoomCode("ROOM-SR"),
                        new SyntheticRoomSource(DatacenterDataInputMode.POWER_DRIVEN)),
                new SiteDatasetPlan.RoomEntry(new RoomCode("ROOM-ST"),
                        new SyntheticRoomSource(DatacenterDataInputMode.TEMPERATURE_DRIVEN)),
                new SiteDatasetPlan.RoomEntry(new RoomCode("ROOM-SA"),
                        new SyntheticRoomSource(DatacenterDataInputMode.TEMPERATURE_DRIVEN))));

        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site,
                Duration.ofSeconds(1), RoomSeedPolicy.of(SEED), plan)) {
            for (int point = 1; point <= 6; point++) assertEquals(point, coordinator.step().index());

            assertEquals(5, coordinator.lastSnapshot().orElseThrow().rooms().size());
            // Only the replayed rooms have observations; the generated ones have none.
            assertTrue(coordinator.trace(new RoomCode("ROOM-RU"), SHARED, 1).isPresent());
            assertTrue(coordinator.trace(new RoomCode("ROOM-RP"), SHARED, 1).isPresent());
            for (String generated : List.of("ROOM-SR", "ROOM-ST", "ROOM-SA"))
                assertTrue(coordinator.trace(new RoomCode(generated), SHARED, 1).isEmpty(),
                        generated + " generates its inputs and has no observation");

            // Every room kept the granularities it declares; a plan substitutes the mode only.
            assertEquals(PowerInputGranularity.RACK, rackPower.powerInputGranularity());
            assertEquals(TemperatureInputGranularity.AISLE,
                    temperatureAisle.temperatureInputGranularity());
            assertTrue(coordinator.planCompleted());
        }
    }

    /** A plan refuses the two shapes replay does not admit, naming both values. */
    @Test
    void aPlanRefusesToReplayWhatReplayDoesNotAdmit() throws IOException {
        Replayed room = replayed("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20,
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START.plusSeconds(12));
        assertThrows(IllegalArgumentException.class, () -> new ReplayRoomSource(
                DatacenterDataInputMode.TEMPERATURE_DRIVEN, room.workbook(),
                new RoomDatasetBinding("MS09-ROOM-01", "CPZ-MS08", "v1", "P01"),
                ScenarioCatalog.HOLD_3S), "TEMPERATURE_DRIVEN is never replayed");

        // POWER_DRIVEN over a RACK room is refused when the plan is built against the site.
        DatacenterDefinition rackRoom = SiteDatasetFixtures.compositionRoom("ROOM-01",
                DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                TemperatureInputGranularity.RACK);
        SiteDatasetPlan rackPlan = SiteDatasetPlan.of(START, 6, Duration.ofSeconds(1),
                List.of(new SiteDatasetPlan.RoomEntry(ROOM_01, new ReplayRoomSource(
                        DatacenterDataInputMode.POWER_DRIVEN, room.workbook(),
                        new RoomDatasetBinding("MS09-ROOM-01", "CPZ-MS08", "v1", "P01"),
                        ScenarioCatalog.HOLD_3S))));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> rackPlan.effectiveSite(site(List.of(rackRoom))));
        assertTrue(refused.getMessage().contains("RACK"), refused.getMessage());
    }

    // ------------------------------------------------------------------ E05, the control

    /**
     * E05: an offline server keeps its observation, consumes nothing and produces zero.
     *
     * <p>The neighbour in the same rack is the control: same room, same tick, same series, and it
     * consumes. So what is demonstrated is the status of one server, not a property of the run.
     */
    @Test
    void anOfflineServerKeepsItsObservationAndConsumesNothing() throws IOException {
        Replayed room = replayed("ROOM-01", DatacenterDataInputMode.POWER_DRIVEN, 20,
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START.plusSeconds(12));
        try (DatacenterSiteCoordinator site = coordinator(List.of(room), START, 6,
                Duration.ofSeconds(1))) {
            site.powerOffServer(ROOM_01, SHARED);
            for (int point = 1; point <= 6; point++) site.step();

            SiteDatasetTrace off = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            double utilization = ReferenceArithmetic.recordedUtilization(20, 0, 0);
            assertEquals(ReferenceArithmetic.recordedWatts(100.0, 300.0, utilization),
                    off.observation().number("electricalPowerWatts"), 1e-9,
                    "the observation is there, whole and unmodified");
            assertFalse(off.wasConsumed(), "an eligible input is not a consumed one");
            assertEquals(0.0, off.resultPowerWatts());
            assertEquals(HardwareStatus.OFFLINE, off.status());

            SiteDatasetTrace neighbour = site.trace(ROOM_01,
                    new ServerLocation("C01", "R01", "S02"), 1).orElseThrow();
            assertTrue(neighbour.wasConsumed(), "the control in the same rack consumes");
            assertTrue(neighbour.resultPowerWatts() > 0.0);
        }
    }
}

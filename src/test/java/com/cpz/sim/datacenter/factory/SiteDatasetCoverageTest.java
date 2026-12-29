package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.cpz.sim.datacenter.factory.SiteDatasetFixtures.START;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a run's imported observations reach every instant its grid names.
 *
 * <p>Every scenario is built in memory by {@link SiteDatasetFixtures}. Nothing here constructs an
 * engine, a session or a clock, which is the point: coverage is decided before any of those exist.
 *
 * @author CPZ
 */
class SiteDatasetCoverageTest {

    private static final Duration STEP = Duration.ofSeconds(1);
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation FIRST = new ServerLocation("C01", "R01", "S01");

    // Fixtures

    private static SiteDatasetCoverage coverage(Instant start, int points,
            SiteDatasetFixtures.RoomSpec... rooms) {
        return coverage(start, points, START, COVERAGE_END, rooms);
    }

    private static SiteDatasetCoverage coverage(Instant start, int points, Instant coverageStart,
            Instant coverageEnd, SiteDatasetFixtures.RoomSpec... rooms) {
        List<RoomDatasetImport> imports = new ArrayList<>();
        Map<RoomCode, Datacenter> models = new java.util.LinkedHashMap<>();
        for (SiteDatasetFixtures.RoomSpec spec : rooms) {
            imports.add(SiteDatasetFixtures.imported(spec,
                    SiteDatasetFixtures.dataset(spec, coverageStart, coverageEnd),
                    DatacenterDataInputMode.UTILIZATION_DRIVEN));
            models.put(spec.code(), SiteDatasetFixtures.model(spec));
        }
        SiteDatasetPlan plan = SiteDatasetFixtures.plan(start, points, STEP,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, rooms);
        return SiteDatasetCoverage.of(SiteDatasetFixtures.site(plan,
                imports.toArray(RoomDatasetImport[]::new)), models);
    }

    private static SiteDatasetCoverage twoRooms() {
        return coverage(START, 12, SiteDatasetFixtures.firstRoom(2), SiteDatasetFixtures.secondRoom(2));
    }

    // The selection oracle

    /**
     * The published selection table of the external fixtures, reproduced over observations this
     * test generates with the same rule. Times are seconds after the start of the run.
     */
    @ParameterizedTest
    @CsvSource({
            " 1, 0, 0, 0.20, 150.0,  0, 0.55, 448.0",
            " 2, 1, 0, 0.20, 150.0,  0, 0.55, 448.0",
            " 3, 2, 0, 0.20, 150.0,  2, 0.58, 459.4",
            " 4, 3, 3, 0.23, 156.0,  2, 0.58, 459.4",
            " 5, 4, 3, 0.23, 156.0,  4, 0.61, 470.8",
            " 6, 5, 3, 0.23, 156.0,  4, 0.61, 470.8",
            " 7, 6, 6, 0.26, 162.0,  6, 0.64, 482.2",
            " 8, 7, 6, 0.26, 162.0,  6, 0.64, 482.2",
            " 9, 8, 6, 0.26, 162.0,  8, 0.67, 493.6",
            "10, 9, 9, 0.29, 168.0,  8, 0.67, 493.6",
            "11,10, 9, 0.29, 168.0, 10, 0.70, 505.0",
            "12,11, 9, 0.29, 168.0, 10, 0.70, 505.0"})
    void theSelectionMatchesThePublishedOracle(int point, int querySecond, int firstSource,
            double firstUtilization, double firstWatts, int secondSource, double secondUtilization,
            double secondWatts) {
        SiteDatasetCoverage coverage = twoRooms();
        assertEquals(START.plusSeconds(querySecond),
                coverage.queryAt(point));

        DatasetRow first = coverage.observationAt(ROOM_01, FIRST, point);
        assertEquals(START.plusSeconds(firstSource).toString(), first.text("timestampUtc"));
        assertEquals(firstUtilization, first.number("utilizationFraction"), 1e-9);
        assertEquals(firstWatts, first.number("electricalPowerWatts"), 1e-9);

        DatasetRow second = coverage.observationAt(ROOM_02, FIRST, point);
        assertEquals(START.plusSeconds(secondSource).toString(), second.text("timestampUtc"));
        assertEquals(secondUtilization, second.number("utilizationFraction"), 1e-9);
        assertEquals(secondWatts, second.number("electricalPowerWatts"), 1e-9);
    }

    @Test
    void theWholeIntervalOfBothRoomsIsCovered() {
        SiteDatasetCoverage coverage = twoRooms();
        assertDoesNotThrow(coverage::requireAll);
        assertEquals(List.of(ROOM_01, ROOM_02), coverage.rooms());
        assertEquals(48, coverage.observationCount());
        for (int point = 1; point <= 12; point++) {
            int fixed = point;
            assertDoesNotThrow(() -> coverage.require(fixed));
        }
    }

    // Three clocks

    @Test
    void theGridIsAbsoluteAndIndependentOfEachWorkbookOrigin() {
        // The second room's series starts five seconds after the first one's, and both are asked
        // for the same absolute instants.
        SiteDatasetFixtures.RoomSpec late = new SiteDatasetFixtures.RoomSpec("ROOM-02",
                "MS08-ROOM-02", 1, 55, List.of(5, 6, 7, 8), 220.0f, 600.0f, Duration.ofSeconds(2));
        SiteDatasetFixtures.RoomSpec early = SiteDatasetFixtures.firstRoom(1);

        SiteDatasetCoverage shifted = coverage(START.plusSeconds(5), 4, early, late);
        assertDoesNotThrow(shifted::requireAll);
        assertEquals(START.plusSeconds(5).toString(),
                shifted.observationAt(ROOM_02, FIRST, 1).text("timestampUtc"));
        // The first room answers the same instant from its own, earlier, sample.
        assertEquals(START.plusSeconds(3).toString(),
                shifted.observationAt(ROOM_01, FIRST, 1).text("timestampUtc"));

        // From the start of the run the later room has nothing yet.
        SiteDatasetCoverage fromZero = coverage(START, 4, early, late);
        SiteDatasetAvailabilityException refused =
                assertThrows(SiteDatasetAvailabilityException.class, fromZero::requireAll);
        assertEquals(ROOM_02, refused.failure().room());
        assertEquals(1, refused.failure().point());
        assertEquals(START, refused.failure().requestedUtc());
        assertEquals(START.plusSeconds(5), refused.failure().datasetOrigin());
    }

    @Test
    void aLateStartAsksForLaterInstantsAndNothingIsPreheated() {
        SiteDatasetCoverage coverage = coverage(START.plusSeconds(5), 7,
                SiteDatasetFixtures.firstRoom(2), SiteDatasetFixtures.secondRoom(2));
        assertDoesNotThrow(coverage::requireAll);
        // The first point of a run that starts at five seconds is the sixth row of the oracle.
        assertEquals(START.plusSeconds(3).toString(),
                coverage.observationAt(ROOM_01, FIRST, 1).text("timestampUtc"));
        assertEquals(START.plusSeconds(4).toString(),
                coverage.observationAt(ROOM_02, FIRST, 1).text("timestampUtc"));
        assertEquals(0.23, coverage.observationAt(ROOM_01, FIRST, 1).number("utilizationFraction"));
        assertEquals(0.61, coverage.observationAt(ROOM_02, FIRST, 1).number("utilizationFraction"));
        // Its last point is the twelfth of the original run.
        assertEquals(START.plusSeconds(9).toString(),
                coverage.observationAt(ROOM_01, FIRST, 7).text("timestampUtc"));
    }

    @Test
    void neitherTheNominalCadenceNorTheRowOrderMovesTheGrid() {
        SiteDatasetFixtures.RoomSpec spec = SiteDatasetFixtures.firstRoom(2);
        CustomerDataset ordered = SiteDatasetFixtures.dataset(spec, START, COVERAGE_END);
        CustomerDataset shuffled = SiteDatasetFixtures.dataset(spec, START, COVERAGE_END,
                java.util.Collections::reverse);
        // A workbook that claims a sampling interval of 900 s while sampling every 3 s.
        java.util.Map<String, Object> metadata =
                new java.util.LinkedHashMap<>(ordered.metadata());
        metadata.put("nominalSamplingIntervalSeconds", 900.0);
        CustomerDataset misdeclared = new CustomerDataset(metadata, ordered.sheets());

        for (CustomerDataset variant : List.of(ordered, shuffled, misdeclared)) {
            RoomDatasetImport imported = SiteDatasetFixtures.imported(spec, variant,
                    DatacenterDataInputMode.UTILIZATION_DRIVEN);
            SiteDatasetPlan plan = SiteDatasetFixtures.plan(START, 12, STEP,
                    DatacenterDataInputMode.UTILIZATION_DRIVEN, spec);
            SiteDatasetCoverage coverage = SiteDatasetCoverage.of(
                    SiteDatasetFixtures.site(plan, imported),
                    Map.of(spec.code(), SiteDatasetFixtures.model(spec)));
            assertDoesNotThrow(coverage::requireAll);
            assertEquals(START.plusSeconds(9).toString(),
                    coverage.observationAt(ROOM_01, FIRST, 12).text("timestampUtc"));
            assertEquals(0.20,
                    coverage.observationAt(ROOM_01, FIRST, 1).number("utilizationFraction"));
        }
    }

    // Retention, on its own

    @Test
    void anObservationIsUsableUntilOneNanosecondBeforeItExpires() {
        // One sample at the origin, held for three seconds.
        SiteDatasetFixtures.RoomSpec single = new SiteDatasetFixtures.RoomSpec("ROOM-01",
                "MS08-ROOM-01", 1, 20, List.of(0), 100.0f, 300.0f, Duration.ofSeconds(3));
        RoomDatasetImport imported = SiteDatasetFixtures.imported(single,
                SiteDatasetFixtures.dataset(single, START, START.plusSeconds(60)),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        Map<RoomCode, Datacenter> models = Map.of(single.code(), SiteDatasetFixtures.model(single));

        assertDoesNotThrow(() -> SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                SiteDatasetPlan.of(START.plusSeconds(3).minusNanos(1), 1, STEP,
                        List.of(new SiteDatasetPlan.RoomEntry(single.code(),
                                SiteDatasetFixtures.replay(single,
                                        DatacenterDataInputMode.UTILIZATION_DRIVEN)))),
                imported), models).requireAll());

        SiteDatasetAvailabilityException expired = assertThrows(SiteDatasetAvailabilityException.class,
                () -> SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                        SiteDatasetPlan.of(START.plusSeconds(3), 1, STEP,
                                List.of(new SiteDatasetPlan.RoomEntry(single.code(),
                                        SiteDatasetFixtures.replay(single,
                                                DatacenterDataInputMode.UTILIZATION_DRIVEN)))),
                        imported), models).requireAll());
        assertEquals(Duration.ofSeconds(3), expired.failure().maximumHold());
        assertEquals(START.plusSeconds(3), expired.failure().requestedUtc());
        assertTrue(expired.failure().describe().contains("No unexpired sample"),
                expired.failure().describe());
    }

    @Test
    void anExactSampleIsTheOneSelectedAndAQueryBeforeTheFirstHasNothing() {
        SiteDatasetCoverage coverage = twoRooms();
        // Exact: the query lands on a sample instant and that sample is chosen.
        assertEquals(START.plusSeconds(6).toString(),
                coverage.observationAt(ROOM_01, FIRST, 7).text("timestampUtc"));

        SiteDatasetFixtures.RoomSpec spec = SiteDatasetFixtures.firstRoom(1);
        RoomDatasetImport imported = SiteDatasetFixtures.imported(spec,
                SiteDatasetFixtures.dataset(spec, START.plusSeconds(1), COVERAGE_END),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        SiteDatasetAvailabilityException before = assertThrows(SiteDatasetAvailabilityException.class,
                () -> SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                        SiteDatasetFixtures.plan(START, 2, STEP,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN, spec), imported),
                        Map.of(spec.code(), SiteDatasetFixtures.model(spec))).requireAll());
        assertEquals(1, before.failure().point());
        assertEquals(START, before.failure().requestedUtc());
    }

    // Declared coverage, on its own

    @Test
    void theDeclaredCoverageEndIsExclusiveAndIsCheckedBeforeRetention() {
        SiteDatasetFixtures.RoomSpec spec = new SiteDatasetFixtures.RoomSpec("ROOM-01",
                "MS08-ROOM-01", 1, 20, List.of(0), 100.0f, 300.0f, Duration.ofDays(1));
        RoomDatasetImport imported = SiteDatasetFixtures.imported(spec,
                SiteDatasetFixtures.dataset(spec, START, START.plusSeconds(10)),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        Map<RoomCode, Datacenter> models = Map.of(spec.code(), SiteDatasetFixtures.model(spec));

        // One nanosecond before the declared end is inside; the declared end itself is not, even
        // though the only sample would still be held for a whole day.
        assertDoesNotThrow(() -> SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                SiteDatasetPlan.of(START.plusSeconds(10).minusNanos(1), 1, STEP,
                        List.of(new SiteDatasetPlan.RoomEntry(spec.code(),
                                SiteDatasetFixtures.replay(spec,
                                        DatacenterDataInputMode.UTILIZATION_DRIVEN)))),
                imported), models).requireAll());

        SiteDatasetAvailabilityException beyond = assertThrows(SiteDatasetAvailabilityException.class,
                () -> SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                        SiteDatasetPlan.of(START.plusSeconds(10), 1, STEP,
                                List.of(new SiteDatasetPlan.RoomEntry(spec.code(),
                                        SiteDatasetFixtures.replay(spec,
                                                DatacenterDataInputMode.UTILIZATION_DRIVEN)))),
                        imported), models).requireAll());
        assertTrue(beyond.failure().describe().contains("beyond declared dataset coverage"),
                beyond.failure().describe());
    }

    // Gaps

    @Test
    void aGapInTheMiddleOfTheLastRoomStopsTheRunAtItsOwnPoint() {
        SiteDatasetFixtures.RoomSpec first = SiteDatasetFixtures.firstRoom(1);
        SiteDatasetFixtures.RoomSpec second = SiteDatasetFixtures.secondRoom(1);
        // The second room loses its observation at four seconds; held two, it covers up to six.
        CustomerDataset holed = SiteDatasetFixtures.dataset(second, START, COVERAGE_END,
                rows -> rows.removeIf(values ->
                        START.plusSeconds(4).toString().equals(values.get("timestampUtc"))));

        SiteDatasetPlan plan = SiteDatasetFixtures.plan(START, 12, STEP,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, first, second);
        SiteDatasetCoverage coverage = SiteDatasetCoverage.of(SiteDatasetFixtures.site(plan,
                        SiteDatasetFixtures.imported(first,
                                SiteDatasetFixtures.dataset(first, START, COVERAGE_END),
                                DatacenterDataInputMode.UTILIZATION_DRIVEN),
                        SiteDatasetFixtures.imported(second, holed,
                                DatacenterDataInputMode.UTILIZATION_DRIVEN)),
                Map.of(first.code(), SiteDatasetFixtures.model(first),
                        second.code(), SiteDatasetFixtures.model(second)));

        SiteDatasetAvailabilityException refused =
                assertThrows(SiteDatasetAvailabilityException.class, coverage::requireAll);
        assertEquals(ROOM_02, refused.failure().room());
        // Sample at two seconds, held two: usable at two and three, gone at four.
        assertEquals(5, refused.failure().point());
        assertEquals(START.plusSeconds(4), refused.failure().requestedUtc());
        assertEquals(SiteDatasetAvailabilityPhase.PREPARATION, refused.failure().phase());

        // The first four points are answerable, and the fifth is where it stops.
        for (int point = 1; point <= 4; point++) {
            int fixed = point;
            assertDoesNotThrow(() -> coverage.require(fixed));
        }
        assertEquals(SiteDatasetAvailabilityPhase.TICK,
                assertThrows(SiteDatasetAvailabilityException.class, () -> coverage.require(5))
                        .failure().phase());
    }

    @Test
    void theLastRoomStopsTheRunBeforeTheFirstRoomCouldHaveRunAtAll() {
        // The second room holds two seconds against a one-second grid, which is enough; reducing
        // the first room to two seconds while it samples every three is not.
        SiteDatasetFixtures.RoomSpec starved = new SiteDatasetFixtures.RoomSpec("ROOM-02",
                "MS08-ROOM-02", 1, 55, List.of(0, 2, 4, 6, 8, 10), 220.0f, 600.0f,
                Duration.ofSeconds(1));
        SiteDatasetCoverage coverage =
                coverage(START, 12, SiteDatasetFixtures.firstRoom(1), starved);

        SiteDatasetAvailabilityException refused =
                assertThrows(SiteDatasetAvailabilityException.class, coverage::requireAll);
        assertEquals(ROOM_02, refused.failure().room());
        assertEquals(2, refused.failure().point());
        // The first room, which is perfectly covered, never ran: the check is the whole site's.
        assertEquals("utilizationFraction", refused.failure().metric());
        assertTrue(refused.failure().describe().contains("ROOM-02"), refused.failure().describe());
    }

    @Test
    void theLastPointIsCheckedLikeEveryOther() {
        // Twelve points of one second over samples that end at nine with a three second hold: the
        // last usable instant is eleven, and asking for one more is refused.
        assertDoesNotThrow(() -> coverage(START, 12, SiteDatasetFixtures.firstRoom(1)).requireAll());
        SiteDatasetAvailabilityException refused = assertThrows(SiteDatasetAvailabilityException.class,
                () -> coverage(START, 13, START, START.plusSeconds(60),
                        SiteDatasetFixtures.firstRoom(1)).requireAll());
        assertEquals(13, refused.failure().point());
        assertEquals(START.plusSeconds(12), refused.failure().requestedUtc());
    }

    // The limits of the grid, over a minimal scenario

    @ParameterizedTest
    @ValueSource(ints = {1, 2, SiteDatasetPlan.MAX_POINTS})
    void admittedPointCountsAreCoveredByOneHeldSample(int points) {
        SiteDatasetFixtures.RoomSpec single = new SiteDatasetFixtures.RoomSpec("ROOM-01",
                "MS08-ROOM-01", 1, 20, List.of(0), 100.0f, 300.0f, Duration.ofDays(1));
        RoomDatasetImport imported = SiteDatasetFixtures.imported(single,
                SiteDatasetFixtures.dataset(single, START, START.plus(Duration.ofDays(1))),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        SiteDatasetCoverage coverage = SiteDatasetCoverage.of(SiteDatasetFixtures.site(
                SiteDatasetFixtures.plan(START, points, STEP,
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, single), imported),
                Map.of(single.code(), SiteDatasetFixtures.model(single)));
        assertDoesNotThrow(coverage::requireAll);
        assertEquals(points, coverage.observationCount());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, SiteDatasetPlan.MAX_POINTS + 1})
    void refusedPointCountsNeverReachCoverage(int points) {
        SiteDatasetFixtures.RoomSpec single = SiteDatasetFixtures.firstRoom(1);
        assertThrows(IllegalArgumentException.class, () -> SiteDatasetFixtures.plan(START, points,
                STEP, DatacenterDataInputMode.UTILIZATION_DRIVEN, single));
    }

    @Test
    void aPointOutsideTheGridIsARefusedArgumentAndNotAnAvailabilityFailure() {
        SiteDatasetCoverage coverage = twoRooms();
        for (int point : List.of(0, -1, 13))
            assertThrows(IllegalArgumentException.class, () -> coverage.require(point));
        assertThrows(IllegalArgumentException.class,
                () -> coverage.observationAt(ROOM_01, FIRST, 13));
        assertThrows(IllegalArgumentException.class,
                () -> coverage.observationAt(new RoomCode("ROOM-99"), FIRST, 1));
    }

    @Test
    void nullOrNegativeDurationsAreRefusedBeforeAnyCoverageExists() {
        SiteDatasetFixtures.RoomSpec single = SiteDatasetFixtures.firstRoom(1);
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1)))
            assertThrows(IllegalArgumentException.class, () -> SiteDatasetFixtures.plan(START, 2,
                    invalid, DatacenterDataInputMode.UTILIZATION_DRIVEN, single));
        assertThrows(NullPointerException.class, () -> SiteDatasetFixtures.plan(START, 2, null,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, single));
        assertThrows(IllegalArgumentException.class, () -> new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, single.workbook(),
                SiteDatasetFixtures.binding(single), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SiteDatasetFixtures.plan(
                Instant.MAX.minusSeconds(1), 1000, Duration.ofSeconds(10),
                DatacenterDataInputMode.UTILIZATION_DRIVEN, single));
    }

    // Reading costs nothing

    @Test
    void checkingTheSameInstantTwiceGivesTheSameRowAndConsumesNothing() {
        SiteDatasetCoverage coverage = twoRooms();
        DatasetRow first = coverage.observationAt(ROOM_01, FIRST, 5);
        DatasetRow again = coverage.observationAt(ROOM_01, FIRST, 5);
        assertEquals(first, again);
        coverage.requireAll();
        assertEquals(first, coverage.observationAt(ROOM_01, FIRST, 5));
        assertDoesNotThrow(coverage::requireAll);
    }

    @Test
    void aRoomWithoutAModelIsARefusedArgument() {
        SiteDatasetFixtures.RoomSpec single = SiteDatasetFixtures.firstRoom(1);
        RoomDatasetImport imported = SiteDatasetFixtures.imported(single,
                SiteDatasetFixtures.dataset(single, START, COVERAGE_END),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertThrows(IllegalArgumentException.class, () -> SiteDatasetCoverage.of(
                SiteDatasetFixtures.site(SiteDatasetFixtures.plan(START, 2, STEP,
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, single), imported), Map.of()));
    }
}

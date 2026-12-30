package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The catalogue and its oracles, checked before anything is run against them.
 *
 * <p>An oracle that is wrong is worse than no oracle, because every stage that uses it agrees with
 * it. So the two the later stages lean on are pinned here against values worked out by hand: the
 * twelve selections of the distributed MS08 scenario, and the arithmetic of the published
 * generating rule. Neither {@link ReplaySelectionOracle} nor {@link ReferenceArithmetic} calls the
 * selector, the aggregator or the projection they are used to check.
 *
 * @author CPZ
 */
class ScenarioCatalogTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final Duration ONE_SECOND = Duration.ofSeconds(1);

    // ---------------------------------------------------------------- the catalogue

    @Test
    void theCatalogueNamesEightScenariosOnceEach() {
        List<ScenarioCatalog.Scenario> all = ScenarioCatalog.all();
        assertEquals(8, all.size());
        assertEquals(List.of("E01", "E02", "E03", "E04", "E05", "E06", "E07", "E08"),
                all.stream().map(ScenarioCatalog.Scenario::id).toList());
    }

    @Test
    void onlyTheTwoScenariosWithOutsideInputsStayOutOfTheOrdinarySuite() {
        // E07 reads the distributed workbooks and E08 is the volume shape: neither may make
        // `mvn test` depend on anything the project does not produce itself.
        assertEquals(List.of("E07", "E08"), ScenarioCatalog.all().stream()
                .filter(entry -> entry.suite() == ScenarioCatalog.Suite.EXTERNAL)
                .map(ScenarioCatalog.Scenario::id).toList());
        assertEquals(6, ScenarioCatalog.ordinary().size());
    }

    @Test
    void everyScenarioFixesEverythingARunNeedsToBeReproducible() {
        for (ScenarioCatalog.Scenario scenario : ScenarioCatalog.all()) {
            assertFalse(scenario.rooms().isEmpty(), scenario.id());
            assertFalse(scenario.expectations().isEmpty(), scenario.id());
            assertTrue(scenario.step().toNanos() > 0, scenario.id());
            // A replaying scenario cannot be reproduced without its grid.
            if (scenario.replays()) {
                assertTrue(scenario.startUtc().isPresent(), scenario.id());
                assertTrue(scenario.points().isPresent(), scenario.id());
            }
            for (ScenarioCatalog.Room room : scenario.rooms()) {
                assertTrue(room.online() >= 1, scenario.id() + " " + room.code());
                // The effective seed of a room is derived, never guessed.
                assertEquals(RoomSeedPolicy.derive(scenario.globalSeed(), room.code()),
                        room.effectiveSeed(scenario.globalSeed()), scenario.id());
            }
        }
    }

    @Test
    void theEffectiveSeedsOfTwoRoomsOfOneSiteDiffer() {
        ScenarioCatalog.Scenario scenario = ScenarioCatalog.e03();
        List<Long> seeds = scenario.rooms().stream()
                .map(room -> room.effectiveSeed(scenario.globalSeed())).toList();
        assertEquals(seeds.size(), Set.copyOf(seeds).size(), "two rooms must not share a seed");
    }

    @Test
    void aScenarioThatContradictsTheContractIsRefusedWhenItIsWrittenDown() {
        // Replay admits neither TEMPERATURE_DRIVEN nor POWER_DRIVEN over RACK granularity, so a
        // catalogue entry that asks for one is refused here rather than at run time.
        assertThrows(IllegalArgumentException.class, () -> new ScenarioCatalog.Room("ROOM-X",
                ScenarioCatalog.Inputs.REPLAY, DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                com.cpz.sim.datacenter.input.PowerInputGranularity.SERVER,
                com.cpz.sim.datacenter.input.TemperatureInputGranularity.RACK, 4, 0,
                ScenarioCatalog.OFFSETS_3S, Optional.of(ScenarioCatalog.HOLD_3S)));
        assertThrows(IllegalArgumentException.class, () -> new ScenarioCatalog.Room("ROOM-X",
                ScenarioCatalog.Inputs.REPLAY, DatacenterDataInputMode.POWER_DRIVEN,
                DatacenterDataInputMode.POWER_DRIVEN,
                com.cpz.sim.datacenter.input.PowerInputGranularity.RACK,
                com.cpz.sim.datacenter.input.TemperatureInputGranularity.RACK, 4, 0,
                ScenarioCatalog.OFFSETS_3S, Optional.of(ScenarioCatalog.HOLD_3S)));
        // A room that generates its inputs must not also declare samples.
        assertThrows(IllegalArgumentException.class, () -> new ScenarioCatalog.Room("ROOM-X",
                ScenarioCatalog.Inputs.SYNTHETIC, DatacenterDataInputMode.UTILIZATION_DRIVEN,
                DatacenterDataInputMode.UTILIZATION_DRIVEN,
                com.cpz.sim.datacenter.input.PowerInputGranularity.SERVER,
                com.cpz.sim.datacenter.input.TemperatureInputGranularity.RACK, 4, 0,
                ScenarioCatalog.OFFSETS_3S, Optional.empty()));
    }

    // ---------------------------------------------------------------- the selection oracle

    /**
     * The twelve selections of the distributed scenario, as its table states them.
     *
     * <p>Columns: the point, the query offset in seconds from {@code S}, the offset of the sample
     * that answers it in the room sampled every three seconds, and the same in the room sampled
     * every two. Worked out by hand from "the latest sample at or before the instant asked for,
     * whose age is strictly below the retention", and nothing else.
     */
    @ParameterizedTest
    @CsvSource({
            " 1,  0, 0,  0",
            " 2,  1, 0,  0",
            " 3,  2, 0,  2",
            " 4,  3, 3,  2",
            " 5,  4, 3,  4",
            " 6,  5, 3,  4",
            " 7,  6, 6,  6",
            " 8,  7, 6,  6",
            " 9,  8, 6,  8",
            "10,  9, 9,  8",
            "11, 10, 9, 10",
            "12, 11, 9, 10"})
    void theOracleReproducesTheDistributedSelectionTable(int point, int queryOffset,
            int expectedFirstRoom, int expectedSecondRoom) {
        List<ReplaySelectionOracle.Point> first = ReplaySelectionOracle.resolve(
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START, COVERAGE_END,
                START, 12, ONE_SECOND);
        List<ReplaySelectionOracle.Point> second = ReplaySelectionOracle.resolve(
                ScenarioCatalog.OFFSETS_2S, ScenarioCatalog.HOLD_2S, START, COVERAGE_END,
                START, 12, ONE_SECOND);

        ReplaySelectionOracle.Point one = first.get(point - 1);
        ReplaySelectionOracle.Point two = second.get(point - 1);
        assertEquals(START.plusSeconds(queryOffset), one.requestedUtc(), "query at point " + point);
        assertEquals(expectedFirstRoom, one.sourceOffsetSeconds().orElseThrow(),
                "first room at point " + point);
        assertEquals(expectedSecondRoom, two.sourceOffsetSeconds().orElseThrow(),
                "second room at point " + point);
        assertEquals(queryOffset - expectedFirstRoom, one.ageSeconds().orElseThrow());
        assertEquals(queryOffset - expectedSecondRoom, two.ageSeconds().orElseThrow());
    }

    @Test
    void theQueryAndTheEngineAreOneStepApartAndOnlyLookAlikeAtOneSecond() {
        // S + (k-1)Δ against kΔ. With Δ = 1 s the first is k-1 seconds and the second k seconds,
        // which is why a step of one second cannot tell a swap of the two apart by its numbers
        // alone; with Δ = 5 s the gap is five seconds and any swap is visible.
        List<ReplaySelectionOracle.Point> resolved = ReplaySelectionOracle.resolve(
                List.of(0, 5, 10, 15), Duration.ofSeconds(6), START, START.plusSeconds(20),
                START, 4, Duration.ofSeconds(5));
        for (ReplaySelectionOracle.Point point : resolved) {
            assertEquals(START.plusSeconds(5L * (point.point() - 1)), point.requestedUtc());
            assertEquals(Duration.ofSeconds(5L * point.point()), point.engineElapsed());
            assertNotEquals(point.requestedUtc(), START.plus(point.engineElapsed()),
                    "a step other than the sampling unit separates the two clocks");
        }
    }

    @Test
    void anAgeExactlyEqualToTheRetentionIsAlreadyGone() {
        // Strictly below, not at or below. A sample at 0 with a hold of 3 s answers 0, 1 and 2,
        // and not 3.
        List<ReplaySelectionOracle.Point> resolved = ReplaySelectionOracle.resolve(
                List.of(0), Duration.ofSeconds(3), START, START.plusSeconds(10), START, 4,
                ONE_SECOND);
        assertEquals(List.of(true, true, true, false),
                resolved.stream().map(ReplaySelectionOracle.Point::answerable).toList());
        assertEquals(4, ReplaySelectionOracle.firstGap(resolved).orElseThrow().point());
        assertFalse(ReplaySelectionOracle.fullyCovered(resolved));
    }

    @Test
    void aSampleOutsideTheDeclaredCoverageIsNotUsableHoweverFreshItIs() {
        // The declared end bounds replay even when a retention would reach past it.
        List<ReplaySelectionOracle.Point> resolved = ReplaySelectionOracle.resolve(
                List.of(0, 5), Duration.ofSeconds(30), START, START.plusSeconds(5), START, 6,
                ONE_SECOND);
        assertTrue(resolved.stream().allMatch(point ->
                point.sourceOffsetSeconds().orElseThrow() == 0),
                "the sample at the exclusive end is outside the coverage");
    }

    @Test
    void theOracleAgreesWithTheProductionGridOnTheInstantEachPointAsksFor() {
        // The one thing the oracle and the plan must agree on is the question; the answer is what
        // the oracle exists to decide independently.
        SiteDatasetPlan plan = SiteDatasetFixtures.plan(START, 12, ONE_SECOND,
                DatacenterDataInputMode.UTILIZATION_DRIVEN,
                SiteDatasetFixtures.firstRoom(2), SiteDatasetFixtures.secondRoom(2));
        List<ReplaySelectionOracle.Point> resolved = ReplaySelectionOracle.resolve(
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START, COVERAGE_END,
                START, 12, ONE_SECOND);
        for (int point = 1; point <= 12; point++)
            assertEquals(plan.queryAt(point), resolved.get(point - 1).requestedUtc(),
                    "point " + point);
    }

    // ---------------------------------------------------------------- the arithmetic oracle

    /** The recorded pairs of the first server of each distributed room, as the table states them. */
    @ParameterizedTest
    @CsvSource({
            "20, 100, 300, 0, 0.20, 150.0",
            "20, 100, 300, 1, 0.23, 156.0",
            "20, 100, 300, 2, 0.26, 162.0",
            "20, 100, 300, 3, 0.29, 168.0",
            "55, 220, 600, 0, 0.55, 448.0",
            "55, 220, 600, 1, 0.58, 459.4",
            "55, 220, 600, 2, 0.61, 470.8",
            "55, 220, 600, 3, 0.64, 482.2",
            "55, 220, 600, 4, 0.67, 493.6",
            "55, 220, 600, 5, 0.70, 505.0"})
    void theArithmeticOracleReproducesTheDistributedObservations(double base, double idle,
            double max, int sample, double expectedUtilization, double expectedWatts) {
        double utilization = ReferenceArithmetic.recordedUtilization(base, 0, sample);
        // A recorded fraction is exact to hundredths, so the tolerance is one part in 1e-12 of it.
        assertEquals(expectedUtilization, utilization, 1e-12);
        // A recorded power is rounded to hundredths by the rule itself, so it is exact at 1e-9 W.
        assertEquals(expectedWatts, ReferenceArithmetic.recordedWatts(idle, max, utilization), 1e-9);
    }

    @Test
    void theFixturesGenerateExactlyWhatTheArithmeticOracleSays() {
        // The project's own fixtures and the oracle are two independent statements of one published
        // rule. If they ever disagree, one of them has drifted and every stage would be wrong.
        for (int server = 0; server < 20; server++)
            for (int sample = 0; sample < 6; sample++) {
                double oracle = ReferenceArithmetic.recordedUtilization(20, server, sample);
                assertEquals(oracle, SiteDatasetFixtures.utilization(20, server, sample), 1e-12,
                        "server " + server + " sample " + sample);
                assertEquals(ReferenceArithmetic.recordedWatts(100.0, 300.0, oracle),
                        SiteDatasetFixtures.watts(100.0f, 300.0f, oracle), 1e-9);
            }
    }

    @Test
    void theReferenceSumIsBetterThanADoubleLoopAndAgreesWithTheCompensatedOne() {
        // One large term and many small ones: the classic shape a naive loop loses.
        List<Double> values = new ArrayList<>();
        values.add(1.0e16);
        for (int index = 0; index < 1_000; index++) values.add(1.0);
        double naive = 0.0;
        for (Double value : values) naive += value;

        double reference = ReferenceArithmetic.sum(values);
        assertEquals(1.0e16 + 1_000.0, reference, 0.0, "the reference keeps every term");
        assertNotEquals(reference, naive, "a double loop loses the small terms, which is the point");

        CompensatedSum compensated = new CompensatedSum();
        for (Double value : values) compensated.add(value);
        assertEquals(reference, compensated.total(), 0.0,
                "the production accumulator must reach the correctly rounded total");
    }

    @Test
    void absencesAndTheInfinitiesStayWhatTheyAreInTheReferenceSum() {
        assertTrue(Double.isNaN(ReferenceArithmetic.sum(List.of(1.0, Double.NaN))));
        assertEquals(Double.POSITIVE_INFINITY,
                ReferenceArithmetic.sum(List.of(1.0, Double.POSITIVE_INFINITY)));
        assertTrue(Double.isNaN(ReferenceArithmetic.sum(
                List.of(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))));
        // Nobody online is an unknown mean, never a mean of zero.
        assertTrue(Double.isNaN(ReferenceArithmetic.onlineWeightedMean(
                List.of(20.0, 30.0), List.of(false, false))));
        assertEquals(30.0, ReferenceArithmetic.onlineWeightedMean(
                List.of(20.0, 30.0), List.of(false, true)));
        // A ratio of sums, not a mean of ratios: with these numbers the two differ.
        assertEquals(410_000.0 / 550_000.0, ReferenceArithmetic.ratioOfSums(
                List.of(400_000.0, 10_000.0), List.of(500_000.0, 50_000.0)), 1e-15);
        assertNotEquals(ReferenceArithmetic.mean(List.of(400_000.0 / 500_000.0, 10_000.0 / 50_000.0)),
                ReferenceArithmetic.ratioOfSums(List.of(400_000.0, 10_000.0),
                        List.of(500_000.0, 50_000.0)));
    }

    @Test
    void wattHoursAreAnAmountAndWattsAreARate() {
        assertEquals(1.0, ReferenceArithmetic.wattHours(3_600.0, Duration.ofSeconds(1)), 1e-12);
        assertEquals(100.0, ReferenceArithmetic.wattHours(100.0, Duration.ofHours(1)), 1e-12);
        // A sub-second step is still an amount, and the nanoseconds are not dropped.
        assertEquals(ReferenceArithmetic.wattHours(3_600.0, Duration.ofMillis(500)),
                0.5, 1e-12);
    }

    // ------------------------------------------------- known perturbations the oracles catch

    @Test
    void aTimePerturbationOfOneStepChangesWhatTheOracleSelects() {
        List<ReplaySelectionOracle.Point> honest = ReplaySelectionOracle.resolve(
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START, COVERAGE_END,
                START, 12, ONE_SECOND);
        // The perturbation under test: asking at kΔ instead of S + (k-1)Δ, which is the engine's
        // clock rather than the grid's question.
        List<ReplaySelectionOracle.Point> shifted = ReplaySelectionOracle.resolve(
                ScenarioCatalog.OFFSETS_3S, ScenarioCatalog.HOLD_3S, START, COVERAGE_END,
                START.plusSeconds(1), 12, ONE_SECOND);
        List<Integer> before = honest.stream()
                .map(point -> point.sourceOffsetSeconds().orElse(-1)).toList();
        List<Integer> after = shifted.stream()
                .map(point -> point.sourceOffsetSeconds().orElse(-1)).toList();
        assertNotEquals(before, after, "a shift of one step must be visible in the selections");
        // And the last point of the shifted grid falls outside the coverage altogether.
        assertEquals(-1, after.getLast());
    }

    @Test
    void anAuthorityPerturbationIsVisibleBecauseTheTwoSeriesDeliberatelyDisagree() {
        // The rule puts recorded power 0.05 of the rating above what the linear model computes from
        // the recorded fraction, so handing back a modelled power where an observation was asked
        // for, or the reverse, changes the number rather than merely the label.
        double utilization = ReferenceArithmetic.recordedUtilization(20, 0, 0);
        double recorded = ReferenceArithmetic.recordedWatts(100.0, 300.0, utilization);
        double modelled = 100.0 + (300.0 - 100.0) * utilization;
        assertEquals(150.0, recorded, 1e-9);
        assertEquals(140.0, modelled, 1e-9);
        assertEquals(10.0, recorded - modelled, 1e-9, "0.05 of the 200 W span, by construction");
    }

    @Test
    void doubleCountingTheTwoItAccumulatorsIsVisibleInTheReferenceSum() {
        // Adding the site accumulator to the per-room one counts IT twice; the reference says so.
        List<Double> perRoom = List.of(120.0, 80.0);
        double site = ReferenceArithmetic.sum(perRoom);
        assertEquals(200.0, site, 1e-12);
        assertEquals(400.0, ReferenceArithmetic.sum(List.of(site, site)), 1e-12);
        assertNotEquals(site, ReferenceArithmetic.sum(List.of(site, site)));
    }

    // ---------------------------------------------------------------- logical reproducibility

    @Test
    void theLogicalContentSurvivesAChangeOfEveryZipMetadatumThereIs() throws IOException {
        SiteDatasetFixtures.RoomSpec spec = SiteDatasetFixtures.firstRoom(3);
        CustomerDataset dataset = SiteDatasetFixtures.dataset(spec, START, COVERAGE_END);
        Path original = SiteDatasetFixtures.writeWorkbook(dataset, temporary.resolve("original.xlsx"));

        // The same entries, repacked: every timestamp moved, the order reversed behind the content
        // types, a comment added and the compression changed. Not one byte of any entry's content
        // is touched, so the two files say exactly the same thing in two different packagings.
        Path repacked = repack(original, temporary.resolve("repacked.xlsx"));

        assertNotEquals(sha256(original), sha256(repacked),
                "the repacked file must really be different bytes, or this proves nothing");

        var loader = new com.cpz.sim.datacenter.dataset.XlsxCustomerDatasetLoader();
        CustomerDataset readOriginal = loader.load(original);
        CustomerDataset readRepacked = loader.load(repacked);

        // The digest a run records is of the bytes, and it is right to differ. The logical digest is
        // of the data, and it is right not to.
        assertEquals(WorkbookLogicalDigest.of(readOriginal), WorkbookLogicalDigest.of(readRepacked),
                "the observations are the same data in both packagings");
        assertEquals(spec.slots() * spec.offsetSeconds().size(),
                readOriginal.rows("ServerSamples").size());
        assertEquals(readOriginal.metadata().get("datasetId"),
                readRepacked.metadata().get("datasetId"));
    }

    @Test
    void writingTheSameObservationsTwiceIsReproducibleDownToTheByteHere() throws IOException {
        // Observed, not promised: this writer happens to produce identical bytes for identical
        // data, which is why the test above has to perturb the packaging deliberately rather than
        // rely on two writings differing. A future POI could change this without changing the data,
        // and the logical digest is what would still hold.
        SiteDatasetFixtures.RoomSpec spec = SiteDatasetFixtures.firstRoom(2);
        CustomerDataset dataset = SiteDatasetFixtures.dataset(spec, START, COVERAGE_END);
        Path first = SiteDatasetFixtures.writeWorkbook(dataset, temporary.resolve("twice-a.xlsx"));
        Path second = SiteDatasetFixtures.writeWorkbook(dataset, temporary.resolve("twice-b.xlsx"));
        var loader = new com.cpz.sim.datacenter.dataset.XlsxCustomerDatasetLoader();
        assertEquals(WorkbookLogicalDigest.of(loader.load(first)),
                WorkbookLogicalDigest.of(loader.load(second)),
                "whatever the bytes do, the data must be the same");
    }

    /** Rewrites a ZIP with new timestamps, a new order, a comment and a different compression. */
    private static Path repack(Path source, Path target) throws IOException {
        List<String> names = new ArrayList<>();
        java.util.Map<String, byte[]> contents = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(source.toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                java.util.zip.ZipEntry entry = entries.nextElement();
                names.add(entry.getName());
                try (var stream = zip.getInputStream(entry)) {
                    contents.put(entry.getName(), stream.readAllBytes());
                }
            }
        }
        // The content types must stay first for a package reader; everything else is reversed.
        List<String> reordered = new ArrayList<>();
        names.stream().filter(name -> name.startsWith("[Content_Types]")).forEach(reordered::add);
        List<String> rest = new ArrayList<>(names);
        rest.removeAll(reordered);
        java.util.Collections.reverse(rest);
        reordered.addAll(rest);

        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
            out.setLevel(java.util.zip.Deflater.BEST_SPEED);
            out.setComment("repacked by ScenarioCatalogTest");
            long stamp = Instant.parse("2001-02-03T04:05:06Z").toEpochMilli();
            for (String name : reordered) {
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(name);
                entry.setTime(stamp);
                out.putNextEntry(entry);
                out.write(contents.get(name));
                out.closeEntry();
            }
        }
        return target;
    }

    @Test
    void theLogicalDigestSeparatesAbsenceFromEmptinessAndTextFromNumber() {
        // An empty field is not a zero and not an absent one, and a digest that folded them
        // together would hide exactly the substitution a dataset check exists to catch.
        assertNotEquals(digestOf("utilizationFraction", null),
                digestOf("utilizationFraction", 0.0));
        assertNotEquals(digestOf("utilizationFraction", 0.0),
                digestOf("utilizationFraction", "0.0"));
        assertNotEquals(digestOf("utilizationFraction", ""),
                digestOf("utilizationFraction", null));
        // And one bit of a double is a difference.
        assertNotEquals(digestOf("utilizationFraction", 0.2),
                digestOf("utilizationFraction", Math.nextUp(0.2)));
    }

    private static String digestOf(String field, Object value) {
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
        if (value != null) values.put(field, value);
        return WorkbookLogicalDigest.of(new CustomerDataset(java.util.Map.of("datasetId", "D"),
                java.util.Map.of("ServerSamples",
                        List.of(new com.cpz.sim.datacenter.dataset.DatasetRow("ServerSamples", 7,
                                values)))));
    }

    private static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(file)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", impossible);
        }
    }

    // ---------------------------------------------------------------- E08, the volume shape

    @Test
    void theVolumeShapeScalesItsDimensionsIndependently() {
        LargeSiteScenario.Dimensions small = new LargeSiteScenario.Dimensions(
                2, 2, 2, 2, 1, 12, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START);
        assertEquals(8, small.serversPerRoom());
        assertEquals(16, small.installed());
        // Twelve points one second apart need samples up to the eleventh second, so with a sample
        // every three seconds that is offsets 0, 3, 6 and 9: four of them.
        assertEquals(4, small.samplesPerServer());
        assertEquals(List.of(0, 3, 6, 9), small.offsetSeconds());
        assertEquals(32, small.rowsPerRoom());
        assertEquals(64, small.rows());

        // Points and rows move independently: more points with the same cadence means more rows,
        // and more servers with the same grid means more rows and the same number of points.
        LargeSiteScenario.Dimensions morePoints = new LargeSiteScenario.Dimensions(
                2, 2, 2, 2, 1, 100, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START);
        assertEquals(34, morePoints.samplesPerServer());
        assertEquals(small.installed(), morePoints.installed());
        LargeSiteScenario.Dimensions moreServers = new LargeSiteScenario.Dimensions(
                2, 4, 2, 2, 1, 12, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START);
        assertEquals(small.samplesPerServer(), moreServers.samplesPerServer());
        assertEquals(32, moreServers.installed());
    }

    @Test
    void theVolumeShapeRefusesDimensionsThatCouldNotBePrepared() {
        // A retention no longer than the sampling interval leaves points nobody can answer, so the
        // run would be refused in preparation. Saying so here costs nothing and saves a harness run.
        assertThrows(IllegalArgumentException.class, () -> new LargeSiteScenario.Dimensions(
                1, 1, 1, 2, 0, 12, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(3), START));
        assertThrows(IllegalArgumentException.class, () -> new LargeSiteScenario.Dimensions(
                1, 1, 1, 2, 2, 12, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START));
    }

    @Test
    void theVolumeShapeBuildsACompleteCompositionWithOfflineServers() {
        LargeSiteScenario.Dimensions dimensions = new LargeSiteScenario.Dimensions(
                2, 2, 2, 2, 1, 12, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START);
        var site = LargeSiteScenario.site(dimensions, DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertEquals(2, site.rooms().size());
        var first = site.rooms().getFirst().definition();
        assertEquals("ROOM-01", first.layout().room().code());
        assertEquals(8, first.servers().size());
        assertEquals(1, first.servers().stream()
                .filter(server -> "OFFLINE".equals(server.status())).count());
        assertEquals(2, first.layout().hotAisles().size());
        assertEquals(2, first.cooling().zones().size());
        assertEquals(2, first.rackCooling().units().size());
        assertEquals(4, first.layout().racks().size());

        // The observations cover every installed server, offline included.
        CustomerDataset dataset = LargeSiteScenario.dataset(dimensions, 0,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertEquals(dimensions.rowsPerRoom(), dataset.rows("ServerSamples").size());
        assertEquals(8, dataset.rows("ServerSamples").stream()
                .map(row -> row.text("column") + "/" + row.text("rackCode") + "/" + row.text("slot"))
                .distinct().count());
    }

    @Test
    void theVolumeShapeStaysInRangeHoweverManyPointsItIsAskedFor() {
        // The regression of MS09g.1. The published rule, (base + j % 14 + 3m) / 100, passes 1.0 at
        // about the twenty-seventh sample, and a recorded fraction outside its declared unit is
        // refused by the validator. A shape whose purpose is to scale the number of points has to
        // stay inside the range for any number of them, and nothing was checking that: the first
        // measurement run of 100 points was refused with 1,197 diagnostics.
        // Every room base the shape can produce, every server of a rack, every sample of a long
        // run. The binding ceiling is the power, not the fraction: the rule records
        // idle + (max - idle) * (u + 0.05), so u must stay at or below 0.95 for the watts to fit
        // the rating. Both halves of the MS09g.1 defect are covered here - the sample index, which
        // broke at 100 points, and the room base, which held for three rooms and broke at the
        // fourth.
        for (int room = 0; room < 40; room++) {
            double base = LargeSiteScenario.baseOf(room);
            for (int server = 0; server < 20; server++)
                for (int sample = 0; sample < 2_000; sample++) {
                    double utilization = LargeSiteScenario.boundedUtilization(base, server, sample);
                    String where = "room " + room + " server " + server + " sample " + sample;
                    assertTrue(utilization >= 0.0 && utilization <= 0.95,
                            where + " gave a fraction of " + utilization);
                    double watts = LargeSiteScenario.boundedWatts(utilization);
                    assertTrue(watts >= 100.0 && watts <= 300.0,
                            where + " gave " + watts + " W against a 300 W rating");
                }
        }
        // Inside one cycle it is the published rule exactly, so the small scenarios are unchanged.
        for (int sample = 0; sample < LargeSiteScenario.SAMPLE_CYCLE; sample++)
            assertEquals(SiteDatasetFixtures.utilization(20, 3, sample),
                    LargeSiteScenario.boundedUtilization(20, 3, sample), 0.0, "sample " + sample);
        // And it keeps varying rather than flattening out, in both dimensions.
        assertNotEquals(LargeSiteScenario.boundedUtilization(20, 0, 30),
                LargeSiteScenario.boundedUtilization(20, 0, 31));
        assertNotEquals(LargeSiteScenario.baseOf(0), LargeSiteScenario.baseOf(1));
    }

    @Test
    void theVolumeShapeIsImportableAtAPointCountPastTheRulesOwnRange() throws IOException {
        // 100 points is past the twenty-seventh sample, which is where the first attempt failed.
        LargeSiteScenario.Dimensions dimensions = new LargeSiteScenario.Dimensions(
                1, 1, 1, 2, 0, 100, ONE_SECOND, Duration.ofSeconds(1), Duration.ofSeconds(2),
                START);
        assertEquals(100, dimensions.samplesPerServer());
        var workbooks = LargeSiteScenario.writeWorkbooks(dimensions,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, temporary);
        SiteDatasetPlan plan = LargeSiteScenario.plan(dimensions,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, workbooks);
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                LargeSiteScenario.site(dimensions, DatacenterDataInputMode.UTILIZATION_DRIVEN),
                dimensions.step(), RoomSeedPolicy.of(ScenarioCatalog.GLOBAL_SEED), plan)) {
            for (int point = 1; point <= dimensions.points(); point++) site.step();
            assertTrue(site.planCompleted());
            assertEquals(100L, site.lastCompletedTick().index());
        }
    }

    @Test
    void theVolumeShapeIsImportableByTheProductionImporter() throws IOException {
        // A small instance of the volume shape, taken all the way through the real import, so the
        // harness of stage g cannot be the first thing to discover the shape is unusable.
        LargeSiteScenario.Dimensions dimensions = new LargeSiteScenario.Dimensions(
                1, 1, 2, 2, 1, 6, ONE_SECOND, Duration.ofSeconds(3), Duration.ofSeconds(4), START);
        var workbooks = LargeSiteScenario.writeWorkbooks(dimensions,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, temporary);
        assertEquals(1, workbooks.size());
        assertTrue(Files.exists(workbooks.get(new RoomCode("ROOM-01"))));

        SiteDatasetPlan plan = LargeSiteScenario.plan(dimensions,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, workbooks);
        assertEquals(dimensions.points(), plan.points());
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                LargeSiteScenario.site(dimensions, DatacenterDataInputMode.UTILIZATION_DRIVEN),
                dimensions.step(), RoomSeedPolicy.of(ScenarioCatalog.GLOBAL_SEED), plan)) {
            for (int point = 1; point <= dimensions.points(); point++)
                assertEquals(point, site.step().index());
            assertTrue(site.planCompleted());
        }
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a site of one room aggregates, checked against figures added up by hand from the reference.
 *
 * <p>This is MS05g.2. It reuses the two trajectories MS05g.1 verified — the traditional
 * {@link TraditionalRoomReference} and the real {@link DatacenterSiteCoordinator} — and adds the
 * half MS05g.1 deliberately left alone: {@link DatacenterSiteSnapshot#operational()}.
 *
 * <p>Every expectation is a {@link SingleRoomAggregateExpectation}, computed from one reference
 * capture with plain arithmetic. {@code DatacenterSiteSnapshot.of}, {@code SiteOperationalSnapshot.of}
 * and the three aggregators are never called to build one.
 *
 * <p>Three absences and two zeros are told apart rather than lumped together: a cooling draw of
 * {@code 0 W} with every room unit switched off is a <em>known</em> zero and a PUE of exactly
 * {@code 1.0}, while a site that keeps no facility ledger has <em>no</em> cooling energy at all, and
 * its three energy-derived figures are {@code NaN}. A site whose servers are all offline draws no IT
 * power, which makes both ratios undefined and both weighted means absent.
 *
 * @author CPZ
 */
class DatacenterSiteSingleRoomAggregateTest {

    private static final long ROOM_SEED = 20261217L;
    private static final long GLOBAL_SEED = 987_654_321L;
    private static final int TICKS = 4;
    private static final RoomCode ROOM_01 = new RoomCode(SingleRoomSiteScenario.FALLBACK_ROOM_CODE);

    @TempDir
    Path directory;

    // The matrix

    /** Every admitted shape: the published aggregate is the hand-computed one, tick by tick. */
    @Test
    void shouldAggregateWhatTheTraditionalCaptureAddsUpToOnEveryAdmittedShape() throws IOException {
        for (SingleRoomSiteScenario scenario : SingleRoomSiteScenario.matrix()) {
            SingleRoomSiteScenario.Files files = scenario.write(directory);
            JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
            compare(loader.load(files.traditional()), loader.loadSite(files.site()),
                    scenario.expectedRoomCode(), scenario.step(), scenario.id());
        }
    }

    // Electricity

    /**
     * A variable IT draw separates the energy ratio from the power one.
     *
     * <p>Both are watts over watts and watt-hours over watt-hours, and on a flat load they would
     * agree at every tick, which would make the comparison unable to tell them apart. The
     * noise-driven route varies the IT draw from tick to tick, so the cumulative ratio lags the
     * instantaneous one; the test requires that gap to be there.
     */
    @Test
    void shouldDistinguishTheEnergyRatioFromThePowerRatioOnAVaryingLoad() throws IOException {
        Trajectory trajectory = trajectoryOf(scenarioNamed("utilization-coupled"));

        List<Double> itPower = trajectory.references().stream()
                .map(step -> step.operationalSnapshot().currentItPowerWatts()).toList();
        assertEquals(TICKS, itPower.stream().distinct().count(),
                "the IT draw must vary for this comparison to mean anything: " + itPower);

        boolean separated = false;
        for (int tick = 1; tick <= TICKS; tick++) {
            SiteElectricalSnapshot electrical = trajectory.aggregateAt(tick).electrical();
            assertTrue(Double.isFinite(electrical.pue()), "tick " + tick);
            assertTrue(Double.isFinite(electrical.energyPue()), "tick " + tick);
            if (Math.abs(electrical.pue() - electrical.energyPue()) > 1.0e-6) separated = true;
        }
        assertTrue(separated, "no tick separated the energy ratio from the power ratio");

        // The last tick is the clearest: the cumulative ratio cannot have followed the instantaneous one.
        SiteElectricalSnapshot last = trajectory.aggregateAt(TICKS).electrical();
        assertNotEquals(last.pue(), last.energyPue());
    }

    /**
     * Without the coupled route there is no facility ledger, and only the energy side goes absent.
     *
     * <p>The room still reports a cooling draw — zero watts, because its units are switched off, and
     * a known zero is not an absence — so power, total and PUE are all known, and the PUE is exactly
     * {@code 1.0}. The accumulated IT energy is still there. What is missing is the cooling energy,
     * and with it the facility energy and the energy ratio.
     */
    @Test
    void shouldKeepPowerAndLoseOnlyTheEnergySideWithoutTheCoupledRoute() throws IOException {
        Trajectory trajectory = trajectoryOf(scenarioNamed("utilization-legacy"));

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "utilization-legacy at tick " + tick;
            SiteElectricalSnapshot electrical = trajectory.aggregateAt(tick).electrical();

            assertTrue(electrical.currentItPowerWatts() > 0.0, where);
            assertEquals(0.0, electrical.coolingPowerWatts(), where + ": a known zero, not an absence");
            assertEquals(electrical.currentItPowerWatts(), electrical.totalFacilityPowerWatts(), where);
            assertEquals(1.0, electrical.pue(), where);

            assertTrue(electrical.consumedItEnergyWh() > 0.0, where);
            assertTrue(Double.isNaN(electrical.consumedCoolingEnergyWh()), where);
            assertTrue(Double.isNaN(electrical.consumedFacilityEnergyWh()), where);
            assertTrue(Double.isNaN(electrical.energyPue()), where);

            assertTrue(trajectory.referenceAt(tick).operationalSnapshot().facilityEnergySnapshot()
                    .isEmpty(), where + ": the room really keeps no facility ledger");
        }
    }

    // Double counting

    /**
     * Dedicated rack cooling is added once to the electricity and once to the capacity.
     *
     * <p>The scenario switches the room units on as well, so both halves contribute a positive
     * amount to both groups: counting either of them twice lands somewhere else entirely, and the
     * check names which half moved.
     */
    @Test
    void shouldCountRoomAndRackCoolingExactlyOnceWithRacksPresent() throws IOException {
        Trajectory trajectory = trajectoryOf(activeRoomCooling(), Duration.ofMinutes(1),
                "active-room-cooling");

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "active-room-cooling at tick " + tick;
            SingleRoomAggregateExpectation expected = trajectory.expectationAt(tick);

            assertTrue(expected.hasDedicatedRackCooling(),
                    where + ": the rack unit must draw power and offer capacity for this to detect anything");
            assertTrue(expected.hasActiveRoomCooling(),
                    where + ": the room units must draw power and offer capacity too");
            expected.assertCountsEachContributionOnce(trajectory.aggregateAt(tick), where);
        }
    }

    /** With no dedicated rack cooling at all, only the room units contribute. */
    @Test
    void shouldCountOnlyTheRoomUnitsWithNoRacksPresent() throws IOException {
        Trajectory trajectory = trajectoryOf(scenarioNamed("utilization-legacy"));

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "utilization-legacy at tick " + tick;
            SingleRoomAggregateExpectation expected = trajectory.expectationAt(tick);

            assertTrue(trajectory.referenceAt(tick).operationalSnapshot().rackCoolingSnapshot().isEmpty(),
                    where + ": this route really has no dedicated rack cooling");
            assertEquals(0.0, expected.rackCoolingElectricalPowerWatts(), where);
            assertEquals(0.0, expected.rackEnabledCoolingCapacityWatts(), where);
            expected.assertCountsEachContributionOnce(trajectory.aggregateAt(tick), where);
        }
    }

    // Capacity

    /** A capture whose equipment is all switched off has zero capacity and a zero fraction. */
    @Test
    void shouldPublishAKnownZeroCapacityRatherThanAnAbsence() throws IOException {
        Trajectory trajectory = trajectoryOf(scenarioNamed("utilization-legacy"));

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "utilization-legacy at tick " + tick;
            SiteCoolingSnapshot cooling = trajectory.aggregateAt(tick).cooling();
            DatacenterOperationalSnapshot room = trajectory.referenceAt(tick).operationalSnapshot();

            assertTrue(room.roomCoolingSnapshot().isPresent(), where + ": the room did capture cooling");
            assertTrue(cooling.hasCapacity(), where + ": a capture with no capacity is still a capture");
            assertEquals(OptionalDouble.of(0.0), cooling.usedCoolingCapacityWatts(), where);
            assertEquals(OptionalDouble.of(0.0), cooling.availableCoolingCapacityWatts(), where);
            assertEquals(OptionalDouble.of(0.0), cooling.coolingCapacityUtilization(), where);
            assertEquals(room.globalCoolingCapacityUtilization(), cooling.coolingCapacityUtilization(),
                    where + ": the site fraction and the local one agree here");
        }
    }

    /**
     * A session with no cooling capture at all cannot be built, so the absent case is fixed here.
     *
     * <p>{@code DatacenterSimulationComposition} refuses to assemble a room without a cooling
     * configuration, so there is no real session in which the three capacity figures go absent and
     * none is invented. What the aggregators do in that case is covered, with values, by
     * {@code SiteCoolingAggregatorTest.shouldLoseAllThreeFiguresWhenASingleRoomCapturedNoCooling}
     * and {@code SiteElectricalAggregatorTest.shouldLoseCoolingTotalAndPowerRatioWhenOneRoomDoesNotReportCoolingPower}.
     * This test pins the reason the case is unreachable, so that a change making it reachable fails
     * here first.
     */
    @Test
    void shouldRefuseToAssembleARoomWithoutAnyCoolingConfiguration() throws IOException {
        Path file = CompositionScenario.write(directory, "ms05g-no-cooling", root -> {
            root.put("dataInputMode", "UTILIZATION_DRIVEN");
            root.remove("roomAirTemperature");
            root.remove("rackCooling");
            root.remove("cooling");
        });
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(file);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> new DatacenterSiteCoordinator(
                site, Duration.ofMinutes(1), RoomSeedPolicy.of(GLOBAL_SEED, Map.of(ROOM_01, ROOM_SEED))));
        assertTrue(describe(failure).contains("requires a cooling configuration"), describe(failure));
    }

    // Servers

    /**
     * A site whose servers are all offline weighs nothing, and says so rather than guessing.
     *
     * <p>The room is real and so is the session: every server declares {@code OFFLINE} and the
     * health stage leaves it there. The counters are still exact, the installed and maximum IT draw
     * are still reported, and what goes absent is everything an online server would have supported:
     * both weighted means, the PUE — because no IT power is drawn — and the energy ratio.
     *
     * <p>This is the one place where the site deliberately disagrees with the room. With nothing
     * online the local provider reports the ambient temperature, which is a sensible answer for one
     * room; the site, which must be able to add rooms together, has no weight to give it and reports
     * an absence. Neither is wrong and the two are not required to match.
     */
    @Test
    void shouldLeaveBothMeansAndBothRatiosAbsentWhenNothingIsOnline() throws IOException {
        Trajectory trajectory = trajectoryOf(allServersOffline(), Duration.ofMinutes(1), "all-offline");

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "all-offline at tick " + tick;
            SiteOperationalSnapshot aggregate = trajectory.aggregateAt(tick);
            SiteServerSnapshot servers = aggregate.servers();
            SiteElectricalSnapshot electrical = aggregate.electrical();
            DatacenterOperationalSnapshot room = trajectory.referenceAt(tick).operationalSnapshot();

            assertEquals(8L, servers.installedServerCount(), where);
            assertEquals(0L, servers.onlineServerCount(), where);
            assertEquals(8L, servers.offlineServerCount(), where);
            assertFalse(servers.hasOnlineServers(), where);
            assertTrue(Double.isNaN(servers.averageOnlineServerTemperatureCelsius()), where);
            assertTrue(Double.isNaN(servers.totalItUtilization()), where);

            // The intentional disagreement with the room, stated rather than asserted away.
            assertTrue(Double.isFinite(room.averageOnlineServerTemperatureCelsius()),
                    where + ": the room still answers with its ambient temperature");
            assertNotEquals(room.averageOnlineServerTemperatureCelsius(),
                    servers.averageOnlineServerTemperatureCelsius(), where);

            // IT draws nothing, so both ratios are undefined, while the rest stays known.
            assertEquals(0.0, electrical.currentItPowerWatts(), where);
            assertEquals(0.0, electrical.consumedItEnergyWh(), where);
            assertTrue(electrical.idleItPowerWatts() > 0.0, where);
            assertTrue(electrical.maxItPowerWatts() > 0.0, where);
            assertTrue(electrical.coolingPowerWatts() > 0.0, where);
            assertEquals(electrical.coolingPowerWatts(), electrical.totalFacilityPowerWatts(), where);
            assertTrue(Double.isNaN(electrical.pue()), where);
            assertTrue(Double.isNaN(electrical.energyPue()), where);

            // The capacity side is unaffected by the servers being offline.
            assertTrue(aggregate.cooling().hasCapacity(), where);
            assertTrue(aggregate.cooling().availableCoolingCapacityWatts().orElseThrow() > 0.0, where);
        }
    }

    // The numeric comparison itself

    /**
     * Nothing that is not a finite number is ever "close" to anything, in either position.
     *
     * <p>The comparison divides a difference by a threshold derived from the expected value, and both
     * go to infinity when the expected value does: {@code |INF - 42|} is {@code INF}, the threshold
     * {@code 1e-9 * INF} is {@code INF}, and {@code INF <= INF} holds. The accident is one-sided —
     * with the finite figure first the threshold stays finite and the comparison refuses — so a test
     * that only passed the operands one way round would not see it. These do both.
     *
     * <p>No expectation here recomputes the threshold; each case states the verdict outright.
     */
    @Test
    void shouldRefuseEveryNonFiniteOperandOfTheNumericComparison() {
        assertAll(
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.POSITIVE_INFINITY, 42.0), "+INF expected against a finite 42"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.NEGATIVE_INFINITY, 42.0), "-INF expected against a finite 42"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        42.0, Double.POSITIVE_INFINITY), "finite 42 expected against +INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        42.0, Double.NEGATIVE_INFINITY), "finite 42 expected against -INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY), "+INF against +INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY), "-INF against -INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY), "+INF against -INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY), "-INF against +INF"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.NaN, 42.0), "NaN expected against a finite 42"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        42.0, Double.NaN), "finite 42 expected against NaN"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(
                        Double.NaN, Double.NaN), "NaN against NaN"));
    }

    /**
     * Finite figures keep being judged on their own merits.
     *
     * <p>The control that the refusal above did not simply make the comparison refuse everything:
     * equal figures agree, a difference a reordered sum could plausibly leave behind is accepted, and
     * one no reordering could produce is not. The admissible and the excessive cases are four orders
     * of magnitude either side of the threshold, so neither sits on the boundary.
     *
     * <p>Symmetry is deliberately not required in general: the threshold scales with the
     * <em>expected</em> value, so swapping the operands is a different question, not the same one.
     */
    @Test
    void shouldStillJudgeFiniteFiguresOnTheirOwnMerits() {
        assertAll(
                () -> assertTrue(SingleRoomAggregateExpectation.isClose(42.0, 42.0), "equal"),
                () -> assertTrue(SingleRoomAggregateExpectation.isClose(0.0, 0.0), "both zero"),
                () -> assertTrue(SingleRoomAggregateExpectation.isClose(-7.5, -7.5), "equal and negative"),
                () -> assertTrue(SingleRoomAggregateExpectation.isClose(1000.0, 1000.0 + 1.0e-10),
                        "a difference a reordered sum could leave behind"),
                () -> assertTrue(SingleRoomAggregateExpectation.isClose(1.0, 1.0 + 1.0e-13),
                        "a difference of a few units in the last place"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(1000.0, 1000.1),
                        "a difference no reordering could produce"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(6000.0, 7000.0),
                        "the cooling draw with the rack counted twice"),
                () -> assertFalse(SingleRoomAggregateExpectation.isClose(0.0, 1.0),
                        "a known zero against a value"));
    }

    /**
     * The assertion built on that comparison refuses the same things, and keeps absences apart.
     *
     * <p>An infinity is never an answer a room could publish, so it is refused even against itself.
     * Two {@code NaN} are two absences and agree; an absence against a zero does not, in either
     * order, because a figure no room reported is not a figure a room reported as zero. The optional
     * form says the same about presence.
     */
    @Test
    void shouldRefuseNonFiniteFiguresThroughTheAssertionAndKeepAbsencesApartFromZero() {
        assertAll(
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.POSITIVE_INFINITY, 42.0, "+INF expected"), "+INF expected against 42"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        42.0, Double.POSITIVE_INFINITY, "+INF found"), "42 expected against +INF"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.NEGATIVE_INFINITY, 42.0, "-INF expected"), "-INF expected against 42"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        42.0, Double.NEGATIVE_INFINITY, "-INF found"), "42 expected against -INF"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, "both +INF"),
                        "two equal positive infinities are still not an answer"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, "both -INF"),
                        "two equal negative infinities are still not an answer"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, "opposite infinities"),
                        "opposite infinities"),
                () -> assertDoesNotThrow(() -> SingleRoomAggregateExpectation.assertClose(
                        Double.NaN, Double.NaN, "both absent"), "two absences are the same answer"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        Double.NaN, 0.0, "absent against zero"), "an absence is not a zero"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        0.0, Double.NaN, "zero against absent"), "a zero is not an absence"),
                () -> assertDoesNotThrow(() -> SingleRoomAggregateExpectation.assertClose(
                        OptionalDouble.empty(), OptionalDouble.empty(), "both empty"),
                        "two empty optionals agree"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        OptionalDouble.empty(), OptionalDouble.of(0.0), "empty against present zero"),
                        "an absent figure is not a present zero"),
                () -> assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.assertClose(
                        OptionalDouble.of(0.0), OptionalDouble.empty(), "present zero against empty"),
                        "a present zero is not an absent figure"));
    }

    // Machinery

    /** One scenario run twice: the traditional reference and the real site, tick by tick. */
    private record Trajectory(
            List<DatacenterSimulationStepSnapshot> references,
            List<SiteOperationalSnapshot> aggregates,
            List<SingleRoomAggregateExpectation> expectations
    ) {

        DatacenterSimulationStepSnapshot referenceAt(int tick) {
            return references.get(tick - 1);
        }

        SiteOperationalSnapshot aggregateAt(int tick) {
            return aggregates.get(tick - 1);
        }

        SingleRoomAggregateExpectation expectationAt(int tick) {
            return expectations.get(tick - 1);
        }
    }

    private Trajectory trajectoryOf(SingleRoomSiteScenario scenario) throws IOException {
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        return compare(loader.load(files.traditional()), loader.loadSite(files.site()),
                scenario.expectedRoomCode(), scenario.step(), scenario.id());
    }

    private Trajectory trajectoryOf(Path file, Duration step, String variant) {
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        return compare(loader.load(file), loader.loadSite(file), ROOM_01, step, variant);
    }

    /**
     * Runs both sides of one scenario and checks the aggregate of every tick.
     *
     * <p>The reference is advanced first and the site second, as in MS05g.1, so a tick of one side
     * can never be read from the other. The published pair is taken only through the coordinator's
     * two queries.
     */
    private Trajectory compare(DatacenterDefinition definition, DatacenterSiteDefinition site,
            RoomCode code, Duration step, String variant) {
        TraditionalRoomReference reference = TraditionalRoomReference.of(
                SingleRoomSiteScenario.scoped(definition, SingleRoomSiteScenario.FALLBACK_ROOM_CODE),
                step, ROOM_SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step,
                RoomSeedPolicy.of(GLOBAL_SEED, Map.of(code, ROOM_SEED)));

        List<DatacenterSimulationStepSnapshot> references = new ArrayList<>();
        List<SiteOperationalSnapshot> aggregates = new ArrayList<>();
        List<SingleRoomAggregateExpectation> expectations = new ArrayList<>();

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = variant + " room '" + code.value() + "' at tick " + tick;
            DatacenterSimulationStepSnapshot recorded = reference.step();
            coordinator.step();

            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            SiteOperationalSnapshot aggregate = snapshot.operational();
            assertSame(aggregate, coordinator.lastSnapshot().orElseThrow().operational(),
                    "a repeated query must hand back the very same aggregate, " + where);

            // The published step is still the one MS05g.1 compared, so the aggregate is of that step.
            SingleRoomEquivalence.assertSameStep(recorded, snapshot.findRoom(code).orElseThrow(), where);

            SingleRoomAggregateExpectation expected = SingleRoomAggregateExpectation.of(recorded);
            expected.assertMatches(recorded, aggregate, where);

            references.add(recorded);
            aggregates.add(aggregate);
            expectations.add(expected);
        }
        return new Trajectory(List.copyOf(references), List.copyOf(aggregates), List.copyOf(expectations));
    }

    // Scenario files this stage adds on top of the MS05g.1 matrix

    /** The coupled route with the room supply and exhaust units switched on from the origin. */
    private Path activeRoomCooling() throws IOException {
        return CompositionScenario.write(directory, "ms05g-active-room-cooling", root -> {
            root.put("dataInputMode", "UTILIZATION_DRIVEN");
            root.put("powerInputGranularity", "SERVER");
            root.put("temperatureInputGranularity", "RACK");
            ObjectNode cooling = (ObjectNode) root.get("cooling");
            cooling.path("supplyUnits").forEach(unit -> ((ObjectNode) unit).put("initiallyEnabled", true));
            cooling.path("exhaustUnits").forEach(unit -> ((ObjectNode) unit).put("initiallyEnabled", true));
        });
    }

    /** The coupled route with every declared server offline, which the health stage leaves alone. */
    private Path allServersOffline() throws IOException {
        return CompositionScenario.write(directory, "ms05g-all-offline", root -> {
            root.put("dataInputMode", "UTILIZATION_DRIVEN");
            root.put("powerInputGranularity", "SERVER");
            root.put("temperatureInputGranularity", "RACK");
            root.path("servers").forEach(server -> ((ObjectNode) server).put("status", "OFFLINE"));
        });
    }

    private static SingleRoomSiteScenario scenarioNamed(String id) {
        return SingleRoomSiteScenario.matrix().stream().filter(scenario -> scenario.id().equals(id))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + id));
    }

    /** Returns a failure and its causes as text, so a wrapped diagnosis is still readable. */
    private static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            text.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage()).append(" | ");
        return text.toString();
    }
}

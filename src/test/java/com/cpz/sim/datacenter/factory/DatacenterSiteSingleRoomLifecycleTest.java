package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a one-room site keeps, rebuilds and recovers, and what the comparison would catch.
 *
 * <p>This is MS05g.3, the close of MS05. It reuses the reference trajectories of MS05g.1 and the
 * aggregate checks of MS05g.2 and adds the three things a published step has to survive: the other
 * side advancing, a restart, and a failed attempt.
 *
 * <p>Nothing here is rolled back by the test. A controlled failure is induced through the one
 * internal path that already exists for it, {@link SitePublicationObserver}, by a probe of this test
 * that fires exactly once and observes immutable values; the reference is never the injection
 * mechanism, and no observer of production is modified.
 *
 * <p>The last test is a <b>negative control</b>, not a defect: it feeds the comparison two series
 * that are known to differ and requires it to say so, and to say where. Without it, every green run
 * of MS05g.1 and MS05g.2 would be equally consistent with a comparison that cannot fail.
 *
 * @author CPZ
 */
class DatacenterSiteSingleRoomLifecycleTest {

    private static final long ROOM_SEED = 20261217L;
    private static final long GLOBAL_SEED = 987_654_321L;
    private static final int TICKS = 4;
    private static final RoomCode ROOM_01 = new RoomCode(SingleRoomSiteScenario.FALLBACK_ROOM_CODE);

    @TempDir
    Path directory;

    // Probes

    /**
     * Fails one capture of one tick, once, and records the stages a site really went through.
     *
     * <p>It observes immutable values and, at most, throws a prepared instance. It fires once on
     * purpose: a rebuilt site runs the same ticks again, and a fault that repeated itself there
     * would be testing recovery from a permanent defect instead of recovery itself.
     */
    private static final class CaptureProbe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();
        private final long failingTick;
        private final RuntimeException failure;
        private boolean fired;

        CaptureProbe(long failingTick, RuntimeException failure) {
            this.failingTick = failingTick;
            this.failure = failure;
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
            if (fired || tick.index() != failingTick) return;
            fired = true;
            throw failure;
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
        }

        List<String> stages() {
            return List.copyOf(stages);
        }

        boolean fired() {
            return fired;
        }
    }

    // 1 · Conservation while both sides advance

    /**
     * Earlier publications, the other clock and the history survive both sides moving.
     *
     * <p>The route is {@code POWER_DRIVEN} at {@code RACK} granularity with the coupled room, which
     * carries state from tick to tick on both the power and the thermal side, so a step that quietly
     * re-read an input or reused an old capture would show up. The order of advance alternates: the
     * reference goes first on odd rounds and the site on even ones.
     */
    @Test
    void shouldKeepEarlierPublicationsWhileBothSidesAdvanceInEitherOrder() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("power-rack-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        DatacenterDefinition definition = loader.load(files.traditional());
        DatacenterSiteDefinition site = loader.loadSite(files.site());

        TraditionalRoomReference reference = referenceFor(definition, scenario.step());
        DatacenterSiteCoordinator coordinator = coordinatorFor(site, scenario.step());

        List<DatacenterSiteSnapshot> retained = new ArrayList<>();
        List<String> retainedDumps = new ArrayList<>();
        List<String> retainedAggregates = new ArrayList<>();

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "power-rack-coupled at tick " + tick;
            boolean referenceFirst = tick % 2 == 1;

            DatacenterSimulationStepSnapshot recorded;
            if (referenceFirst) {
                SimulationTick siteBefore = coordinator.lastCompletedTick();
                recorded = reference.step();
                assertEquals(siteBefore, coordinator.lastCompletedTick(),
                        "the site must not follow the reference, " + where);
                SimulationTick referenceBefore = reference.currentTick();
                coordinator.step();
                assertEquals(referenceBefore, reference.currentTick(),
                        "the reference must not follow the site, " + where);
            } else {
                SimulationTick referenceBefore = reference.currentTick();
                coordinator.step();
                assertEquals(referenceBefore, reference.currentTick(),
                        "the reference must not follow the site, " + where);
                SimulationTick siteBefore = coordinator.lastCompletedTick();
                recorded = reference.step();
                assertEquals(siteBefore, coordinator.lastCompletedTick(),
                        "the site must not follow the reference, " + where);
            }

            assertEquals(tick, reference.history().size(),
                    "the recorder must receive exactly one entry per step, " + where);

            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            SingleRoomEquivalence.assertSameStep(recorded, snapshot.findRoom(ROOM_01).orElseThrow(), where);
            SingleRoomAggregateExpectation.of(recorded).assertMatches(recorded, snapshot.operational(), where);

            retained.add(snapshot);
            retainedDumps.add(StepSnapshotDump.of(snapshot.findRoom(ROOM_01).orElseThrow()));
            retainedAggregates.add(aggregateDump(snapshot.operational()));

            // Repeated queries read a value that already exists and change nothing.
            int historyBefore = reference.history().size();
            SimulationTick referenceClock = reference.currentTick();
            for (int repeat = 0; repeat < 3; repeat++) {
                assertSame(snapshot, coordinator.lastSnapshot().orElseThrow(), where);
                assertSame(snapshot.operational(), coordinator.lastSnapshot().orElseThrow().operational(), where);
                assertSame(snapshot.findRoom(ROOM_01).orElseThrow(),
                        coordinator.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow(), where);
                assertEquals(snapshot.tick(), coordinator.lastCompletedTick(), where);
            }
            assertEquals(historyBefore, reference.history().size(), where);
            assertEquals(referenceClock, reference.currentTick(), where);

            // Every earlier publication is still the same object and still says the same thing.
            for (int earlier = 0; earlier < retained.size(); earlier++) {
                String at = where + ", retained tick " + (earlier + 1);
                DatacenterSiteSnapshot old = retained.get(earlier);
                assertEquals(earlier + 1, old.tick().index(), at);
                assertEquals(retainedDumps.get(earlier),
                        StepSnapshotDump.of(old.findRoom(ROOM_01).orElseThrow()), at);
                assertEquals(retainedAggregates.get(earlier), aggregateDump(old.operational()), at);
            }
        }

        assertEquals(reference.currentTick(), coordinator.lastCompletedTick());
        assertEquals(TICKS, reference.history().size());
    }

    // 2 · Restart

    /**
     * A restarted site runs the same trajectory again, from a reference rebuilt from scratch.
     *
     * <p>Only the values are required to repeat. The second run builds its own sessions and its own
     * reference builds its own model, engine, composition and sources, so nothing is the same object
     * and nothing is expected to be.
     */
    @Test
    void shouldRebuildTheSameTrajectoryAfterARestart() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        DatacenterDefinition definition = loader.load(files.traditional());
        DatacenterSiteDefinition site = loader.loadSite(files.site());

        TraditionalRoomReference first = referenceFor(definition, scenario.step());
        DatacenterSiteCoordinator coordinator = coordinatorFor(site, scenario.step());

        List<DatacenterSiteSnapshot> firstRun = new ArrayList<>();
        List<String> firstDumps = new ArrayList<>();
        List<String> firstAggregates = new ArrayList<>();
        for (int tick = 1; tick <= TICKS; tick++) {
            DatacenterSimulationStepSnapshot recorded = first.step();
            coordinator.step();
            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            SingleRoomEquivalence.assertSameStep(recorded, snapshot.findRoom(ROOM_01).orElseThrow(),
                    "first run at tick " + tick);
            firstRun.add(snapshot);
            firstDumps.add(StepSnapshotDump.of(snapshot.findRoom(ROOM_01).orElseThrow()));
            firstAggregates.add(aggregateDump(snapshot.operational()));
        }

        coordinator.restart();

        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(new SimulationTick(0L, Duration.ZERO, scenario.step()), coordinator.lastCompletedTick());
        assertTrue(coordinator.lastSnapshot().isEmpty(),
                "a restarted site has published nothing; that is an absence, not a snapshot of tick 0");
        assertTrue(coordinator.lastFailure().isEmpty());
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(List.of(ROOM_01), coordinator.roomCodes());

        // A brand new traditional reference, from the same configuration and the same effective seed.
        TraditionalRoomReference second = referenceFor(definition, scenario.step());
        assertNotSame(first, second);
        assertNotSame(first.datacenter(), second.datacenter());
        assertNotSame(first.composition(), second.composition());
        assertEquals(first.seed(), second.seed());

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = "second run at tick " + tick;
            DatacenterSimulationStepSnapshot recorded = second.step();
            coordinator.step();
            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            DatacenterSimulationStepSnapshot published = snapshot.findRoom(ROOM_01).orElseThrow();

            // The second trajectory agrees with its own reference, with the first run, and with A.
            SingleRoomEquivalence.assertSameStep(recorded, published, where);
            assertEquals(firstDumps.get(tick - 1), StepSnapshotDump.of(published), where + " vs first run");
            assertEquals(firstAggregates.get(tick - 1), aggregateDump(snapshot.operational()),
                    where + " aggregate vs first run");
            SingleRoomAggregateExpectation.of(recorded).assertMatches(recorded, snapshot.operational(), where);

            // Same values, different objects: identity across runs is never required.
            assertNotSame(firstRun.get(tick - 1), snapshot, where);
            assertNotSame(firstRun.get(tick - 1).findRoom(ROOM_01).orElseThrow(), published, where);
        }

        // What the first run published is still exactly what it published, restart or no restart.
        for (int tick = 1; tick <= TICKS; tick++) {
            DatacenterSiteSnapshot old = firstRun.get(tick - 1);
            assertEquals(tick, old.tick().index());
            assertEquals(firstDumps.get(tick - 1),
                    StepSnapshotDump.of(old.findRoom(ROOM_01).orElseThrow()), "retained tick " + tick);
            assertEquals(firstAggregates.get(tick - 1), aggregateDump(old.operational()), "retained tick " + tick);
        }
        assertEquals(TICKS, first.history().size(), "the first recorder received nothing after the restart");
    }

    // 3 · Controlled failure, recovery and isolation

    /**
     * A failed attempt leaves the last publication where it was, and a restart brings the site back.
     *
     * <p>The failure is induced in the one stage no source read reaches, immediately before the real
     * capture, which is the only internal path a test has for it. While the site is {@code FAILED}
     * the published pair is still the same instance, a second advance is rejected without becoming
     * an attempt, and the diagnosis says where the attempt stopped. After {@link
     * DatacenterSiteCoordinator#restart()} the probe is spent, and the rebuilt site matches a
     * reference built from scratch.
     */
    @Test
    void shouldRecoverFromAControlledFailureAndKeepThePreviousPublication() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        DatacenterDefinition definition = loader.load(files.traditional());
        DatacenterSiteDefinition site = loader.loadSite(files.site());

        IllegalStateException prepared = new IllegalStateException("probe: capture refused on purpose");
        CaptureProbe probe = new CaptureProbe(3L, prepared);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, scenario.step(),
                policy(), probe);
        TraditionalRoomReference reference = referenceFor(definition, scenario.step());

        for (int tick = 1; tick <= 2; tick++) {
            DatacenterSimulationStepSnapshot recorded = reference.step();
            coordinator.step();
            SingleRoomEquivalence.assertSameStep(recorded,
                    coordinator.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow(),
                    "before the failure at tick " + tick);
        }

        // The pair to conserve, held by identity.
        SimulationTick lastGoodTick = coordinator.lastCompletedTick();
        DatacenterSiteSnapshot lastGoodSnapshot = coordinator.lastSnapshot().orElseThrow();
        String lastGoodDump = StepSnapshotDump.of(lastGoodSnapshot.findRoom(ROOM_01).orElseThrow());

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertSame(prepared, thrown.getCause());
        assertTrue(probe.fired());

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        SiteStepFailure failure = coordinator.lastFailure().orElseThrow();
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(java.util.Optional.of(ROOM_01), failure.room());
        assertEquals(lastGoodTick, failure.lastCompletedTick());
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(java.util.Optional.of(prepared.getMessage()), failure.causeMessage());
        assertEquals(List.of(), failure.capturedRooms(), "no room was captured before the one that failed");

        // The published pair did not move, and it is the very same instance.
        assertEquals(lastGoodTick, coordinator.lastCompletedTick());
        assertSame(lastGoodSnapshot, coordinator.lastSnapshot().orElseThrow());
        assertEquals(lastGoodDump,
                StepSnapshotDump.of(coordinator.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow()));

        // A second advance is rejected before it becomes an attempt and replaces no diagnosis.
        assertThrows(IllegalStateException.class, coordinator::step);
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertSame(failure, coordinator.lastFailure().orElseThrow());
        assertSame(lastGoodSnapshot, coordinator.lastSnapshot().orElseThrow());

        // The reference never took part in the failure and is still where it was.
        assertEquals(2, reference.history().size());
        assertEquals(2L, reference.currentTick().index());

        coordinator.restart();

        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(new SimulationTick(0L, Duration.ZERO, scenario.step()), coordinator.lastCompletedTick());
        assertTrue(coordinator.lastSnapshot().isEmpty());
        assertTrue(coordinator.lastFailure().isEmpty(), "a successful restart clears the diagnosis");
        assertTrue(coordinator.lastRestartFailure().isEmpty());

        // The probe is spent, and the recovered site matches a reference built from scratch.
        TraditionalRoomReference recovered = referenceFor(definition, scenario.step());
        for (int tick = 1; tick <= TICKS; tick++) {
            DatacenterSimulationStepSnapshot recorded = recovered.step();
            coordinator.step();
            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            SingleRoomEquivalence.assertSameStep(recorded, snapshot.findRoom(ROOM_01).orElseThrow(),
                    "after the restart at tick " + tick);
            SingleRoomAggregateExpectation.of(recorded).assertMatches(recorded, snapshot.operational(),
                    "after the restart at tick " + tick);
        }
        assertTrue(probe.stages().contains("capture:" + ROOM_01.value() + "@3"),
                "the probe really ran on the stage it was meant to: " + probe.stages());

        // What the failed site had published is still intact after everything.
        assertEquals(lastGoodDump, StepSnapshotDump.of(lastGoodSnapshot.findRoom(ROOM_01).orElseThrow()));
    }

    /** A site that fails leaves another site built from the same arguments completely alone. */
    @Test
    void shouldLeaveAnotherSiteUntouchedWhileOneFails() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        DatacenterDefinition definition = loader.load(files.traditional());
        DatacenterSiteDefinition site = loader.loadSite(files.site());

        CaptureProbe probe = new CaptureProbe(3L, new IllegalStateException("probe: capture refused"));
        DatacenterSiteCoordinator failing = new DatacenterSiteCoordinator(site, scenario.step(),
                policy(), probe);
        DatacenterSiteCoordinator surviving = coordinatorFor(site, scenario.step());
        TraditionalRoomReference reference = referenceFor(definition, scenario.step());

        for (int tick = 1; tick <= 2; tick++) {
            failing.step();
            surviving.step();
        }
        assertThrows(DatacenterSiteCoordinationException.class, failing::step);
        assertEquals(DatacenterSiteCoordinator.State.FAILED, failing.state());
        assertEquals(2L, failing.lastCompletedTick().index());

        // The other site never noticed, and still publishes what the traditional reference records.
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, surviving.state());
        assertEquals(2L, surviving.lastCompletedTick().index());
        assertTrue(surviving.lastFailure().isEmpty());
        assertNotSame(failing.lastSnapshot().orElseThrow(), surviving.lastSnapshot().orElseThrow());

        for (int tick = 1; tick <= TICKS; tick++) {
            DatacenterSimulationStepSnapshot recorded = reference.step();
            if (tick <= 2) continue;
            surviving.step();
            SingleRoomEquivalence.assertSameStep(recorded,
                    surviving.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow(),
                    "the surviving site at tick " + tick);
        }
        assertEquals(TICKS, surviving.lastCompletedTick().index());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, failing.state());
        assertEquals(2L, failing.lastCompletedTick().index());
    }

    // 4 · Negative control

    /**
     * The comparison does detect a divergence, and says which field diverged.
     *
     * <p>This is a control, isolated from every other test here: both series are produced on purpose
     * and neither is a defect. The first case feeds two effective seeds known to differ on a
     * noise-driven route; the second compares two ticks of the same run against each other. In both
     * the comparison is required to fail and its message is required to name the field, which is what
     * makes a green MS05g.1 and MS05g.2 mean something.
     */
    @Test
    void shouldDetectADivergenceAndNameTheFieldThatDiverged() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(files.traditional());
        RoomScopedDatacenterDefinition room =
                SingleRoomSiteScenario.scoped(definition, SingleRoomSiteScenario.FALLBACK_ROOM_CODE);

        long derived = RoomSeedPolicy.derive(GLOBAL_SEED, ROOM_01.value());
        assertNotEquals(ROOM_SEED, derived);

        DatacenterSimulationStepSnapshot seeded =
                TraditionalRoomReference.of(room, scenario.step(), ROOM_SEED).step();
        TraditionalRoomReference other = TraditionalRoomReference.of(room, scenario.step(), derived);
        DatacenterSimulationStepSnapshot diverged = other.step();

        // The specific difference: the same tick, a different IT draw.
        assertEquals(seeded.tickIndex(), diverged.tickIndex());
        assertNotEquals(seeded.energySnapshot().totalItPowerWatts(),
                diverged.energySnapshot().totalItPowerWatts());

        AssertionError seedFailure = assertThrows(AssertionError.class,
                () -> SingleRoomEquivalence.assertSameStep(seeded, diverged, "negative control: seed"));
        assertTrue(seedFailure.getMessage().contains("first difference at"), seedFailure.getMessage());
        assertTrue(seedFailure.getMessage().contains("totalItPowerWatts"), seedFailure.getMessage());

        // A deliberate tick misalignment is caught on the tick index itself.
        DatacenterSimulationStepSnapshot nextTick = other.step();
        assertNotEquals(diverged.tickIndex(), nextTick.tickIndex());
        AssertionError tickFailure = assertThrows(AssertionError.class,
                () -> SingleRoomEquivalence.assertSameStep(diverged, nextTick, "negative control: tick"));
        assertTrue(tickFailure.getMessage().contains("tickIndex"), tickFailure.getMessage());

        // And the aggregate comparison is just as unwilling to accept the wrong step.
        assertThrows(AssertionError.class, () -> SingleRoomAggregateExpectation.of(seeded)
                .assertMatches(seeded, siteAggregateOf(files, scenario.step(), derived), "negative control"));
    }

    // 5 · What nothing else states explicitly

    /** Two sites built from the same arguments share no object and move independently. */
    @Test
    void shouldShareNothingMutableBetweenTwoSitesOfTheSameConfiguration() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(files.site());

        DatacenterSiteCoordinator left = coordinatorFor(site, scenario.step());
        DatacenterSiteCoordinator right = coordinatorFor(site, scenario.step());
        assertNotSame(left, right);

        left.step();
        left.step();
        assertEquals(DatacenterSiteCoordinator.State.READY, right.state(),
                "building two sites from one definition must not advance either of them");
        assertTrue(right.lastSnapshot().isEmpty());

        right.step();
        assertEquals(1L, right.lastCompletedTick().index());
        assertEquals(2L, left.lastCompletedTick().index());

        // Same configuration and same seed: equal values on equal ticks, and never the same object.
        DatacenterSiteSnapshot leftFirst = null;
        String leftFirstDump = null;
        right.restart();
        left.restart();
        for (int tick = 1; tick <= 2; tick++) {
            left.step();
            right.step();
            DatacenterSiteSnapshot leftSnapshot = left.lastSnapshot().orElseThrow();
            DatacenterSiteSnapshot rightSnapshot = right.lastSnapshot().orElseThrow();
            assertNotSame(leftSnapshot, rightSnapshot);
            assertNotSame(leftSnapshot.findRoom(ROOM_01).orElseThrow(),
                    rightSnapshot.findRoom(ROOM_01).orElseThrow());
            assertEquals(StepSnapshotDump.of(leftSnapshot.findRoom(ROOM_01).orElseThrow()),
                    StepSnapshotDump.of(rightSnapshot.findRoom(ROOM_01).orElseThrow()), "tick " + tick);
            assertEquals(aggregateDump(leftSnapshot.operational()), aggregateDump(rightSnapshot.operational()),
                    "tick " + tick);
            if (tick == 1) {
                leftFirst = leftSnapshot;
                leftFirstDump = StepSnapshotDump.of(leftSnapshot.findRoom(ROOM_01).orElseThrow());
            }
        }

        // The publication of tick 1 is still the publication of tick 1, two advances later.
        assertNotSame(leftFirst, left.lastSnapshot().orElseThrow());
        assertEquals(1L, leftFirst.tick().index(), "the retained publication still carries its own tick");
        assertEquals(2L, left.lastSnapshot().orElseThrow().tick().index());
        assertEquals(leftFirstDump, StepSnapshotDump.of(leftFirst.findRoom(ROOM_01).orElseThrow()),
                "the retained publication still says exactly what it said");
        assertNotEquals(leftFirstDump,
                StepSnapshotDump.of(left.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow()),
                "and it is not the later one");
    }

    // Helpers

    private TraditionalRoomReference referenceFor(DatacenterDefinition definition, Duration step) {
        return TraditionalRoomReference.of(
                SingleRoomSiteScenario.scoped(definition, SingleRoomSiteScenario.FALLBACK_ROOM_CODE),
                step, ROOM_SEED);
    }

    private DatacenterSiteCoordinator coordinatorFor(DatacenterSiteDefinition site, Duration step) {
        return new DatacenterSiteCoordinator(site, step, policy());
    }

    private static RoomSeedPolicy policy() {
        return RoomSeedPolicy.of(GLOBAL_SEED, Map.of(ROOM_01, ROOM_SEED));
    }

    /** Runs one tick of a site seeded with the given effective seed and returns its aggregate. */
    private SiteOperationalSnapshot siteAggregateOf(SingleRoomSiteScenario.Files files, Duration step,
            long seed) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(files.site());
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step,
                RoomSeedPolicy.of(GLOBAL_SEED, Map.of(ROOM_01, seed)));
        coordinator.step();
        return coordinator.lastSnapshot().orElseThrow().operational();
    }

    /**
     * Dumps the three groups of an aggregate, field by field and every {@code double} in hexadecimal.
     *
     * <p>Written out rather than reflected over: {@link StepSnapshotDump} reads a value's accessors
     * reflectively, and the three group records are package-private, so it cannot reach them from the
     * package it lives in. Listing the fields here also makes it plain which ones are compared, so a
     * field added to a group and not added here is a gap a reader can see.
     */
    private static String aggregateDump(SiteOperationalSnapshot aggregate) {
        SiteElectricalSnapshot electrical = aggregate.electrical();
        SiteServerSnapshot servers = aggregate.servers();
        SiteCoolingSnapshot cooling = aggregate.cooling();
        StringBuilder text = new StringBuilder();
        number(text, "electrical.idleItPowerWatts", electrical.idleItPowerWatts());
        number(text, "electrical.maxItPowerWatts", electrical.maxItPowerWatts());
        number(text, "electrical.currentItPowerWatts", electrical.currentItPowerWatts());
        number(text, "electrical.coolingPowerWatts", electrical.coolingPowerWatts());
        number(text, "electrical.totalFacilityPowerWatts", electrical.totalFacilityPowerWatts());
        number(text, "electrical.pue", electrical.pue());
        number(text, "electrical.consumedItEnergyWh", electrical.consumedItEnergyWh());
        number(text, "electrical.consumedCoolingEnergyWh", electrical.consumedCoolingEnergyWh());
        number(text, "electrical.consumedFacilityEnergyWh", electrical.consumedFacilityEnergyWh());
        number(text, "electrical.energyPue", electrical.energyPue());
        text.append("servers.installedServerCount=").append(servers.installedServerCount()).append('\n');
        text.append("servers.onlineServerCount=").append(servers.onlineServerCount()).append('\n');
        text.append("servers.offlineServerCount=").append(servers.offlineServerCount()).append('\n');
        text.append("servers.hasOnlineServers=").append(servers.hasOnlineServers()).append('\n');
        number(text, "servers.averageOnlineServerTemperatureCelsius",
                servers.averageOnlineServerTemperatureCelsius());
        number(text, "servers.totalItUtilization", servers.totalItUtilization());
        text.append("cooling.hasCapacity=").append(cooling.hasCapacity()).append('\n');
        optional(text, "cooling.usedCoolingCapacityWatts", cooling.usedCoolingCapacityWatts());
        optional(text, "cooling.availableCoolingCapacityWatts", cooling.availableCoolingCapacityWatts());
        optional(text, "cooling.coolingCapacityUtilization", cooling.coolingCapacityUtilization());
        return text.toString();
    }

    /** Appends one figure in decimal and in hexadecimal, so a single differing bit shows. */
    private static void number(StringBuilder text, String path, double value) {
        text.append(path).append('=').append(value).append(' ')
                .append(Double.toHexString(value)).append('\n');
    }

    /** Appends one optional figure, telling an absence apart from any value it could hold. */
    private static void optional(StringBuilder text, String path, java.util.OptionalDouble value) {
        if (value.isEmpty()) {
            text.append(path).append("=<empty>").append('\n');
            return;
        }
        number(text, path, value.orElseThrow());
    }

    private static SingleRoomSiteScenario scenarioNamed(String id) {
        return SingleRoomSiteScenario.matrix().stream().filter(scenario -> scenario.id().equals(id))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + id));
    }
}

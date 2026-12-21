package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a coordinator publishes, checked against sessions it does not own.
 *
 * <p>Nothing here is a fixture and nothing is mocked. Every expectation comes from a <b>second set of
 * real sessions</b>, built by {@link DatacenterSiteSessionFactory} from the same definition, the same
 * {@link Duration} and the same {@link RoomSeedPolicy}, advanced by the test itself and captured with
 * {@link RoomSimulationSession#captureCurrentStep()}. The coordinator's own sessions are never read:
 * the only things taken from it are its published tick and its published snapshot.
 *
 * <p>The comparison is by {@link RoomCode}, never by position, and the room of a disagreement is named
 * in the failure message together with the tick. The site-wide aggregate is compared as the three
 * groups it is made of, computed independently over the reference captures, and two representative
 * figures are also derived by hand so the comparison is not purely self-referential; the full numeric
 * oracle of the aggregate belongs to MS05d and is not repeated here.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorPublicationIntegrationTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);

    /** A fractional step: 1.5 s accumulates exactly as a {@link Duration} and never as a double. */
    private static final Duration FRACTIONAL_STEP = Duration.ofMillis(1_500);
    private static final long SEED = 20261217L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode MIXED_COUPLED = new RoomCode("ROOM-COUPLED");
    private static final RoomCode MIXED_UNCOUPLED = new RoomCode("ROOM-UNCOUPLED");

    /**
     * How far two equally valid summation orders of the same finite values may differ, relatively.
     *
     * <p>The aggregator adds the room totals with a compensated sum; the two figures derived by hand
     * below add the same values with plain {@code +}. Both are correct and may disagree by a few units
     * in the last place, about {@code 2e-16} relative. The same {@code 1e-9} the MS05d integration
     * suite justifies is used here, six orders of magnitude above that and far below any discrepancy a
     * wrong set of rooms could produce.
     */
    private static final double SUMMATION_TOLERANCE = 1.0e-9;

    // Probes

    /** Counts the per-room-and-tick samples, so a query that read one could not go unnoticed. */
    private static final class ReadProbe implements WorkloadReadObserver {

        private final Map<String, Integer> reads = new LinkedHashMap<>();

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(room.value() + "@" + tick.index(), 1, Integer::sum);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }

    /** Records every capture and assembly a site really performed, in order. */
    private static final class StageProbe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
        }

        List<String> stages() {
            return List.copyOf(stages);
        }
    }

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    /** Reference sessions: real, independent, and built from the same three arguments. */
    private static Map<RoomCode, RoomSimulationSession> reference(DatacenterSiteDefinition site,
            Duration step) {
        return new DatacenterSiteSessionFactory().create(site, step, RoomSeedPolicy.of(SEED));
    }

    private static SimulationTick tickAt(long index, Duration step) {
        return new SimulationTick(index, step.multipliedBy(index), step);
    }

    /** Advances every reference session once and captures it, which is the order a coordinator uses. */
    private static Map<RoomCode, DatacenterSimulationStepSnapshot> advanceAndCapture(
            Map<RoomCode, RoomSimulationSession> sessions) {
        sessions.values().forEach(RoomSimulationSession::step);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        sessions.forEach((code, session) -> captures.put(code, session.captureCurrentStep()));
        return captures;
    }

    private static String dump(DatacenterSimulationStepSnapshot step) {
        return StepSnapshotDump.of(step);
    }

    /** Dumps a whole publication: its tick, every room in declaration order, and the three groups. */
    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        builder.append(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                builder.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        builder.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        builder.append("servers=").append(snapshot.operational().servers()).append('\n');
        builder.append("cooling=").append(snapshot.operational().cooling()).append('\n');
        return builder.toString();
    }

    /**
     * Compares one publication against the captures of independent reference sessions.
     *
     * <p>The tick is compared whole — index, elapsed time and delta — the rooms by code and in the
     * declaration order of the site, and the aggregate as its three groups, each one recomputed over
     * the reference captures. Absences are compared as absences, never as zeros.
     */
    private static void assertPublicationMatches(
            DatacenterSiteSnapshot published,
            Map<RoomCode, DatacenterSimulationStepSnapshot> referenceCaptures,
            List<RoomCode> declared,
            SimulationTick expectedTick
    ) {
        String at = " at tick " + expectedTick.index();
        assertEquals(expectedTick, published.tick(), "the published tick" + at);
        assertEquals(expectedTick.elapsedTime(), published.tick().elapsedTime(), "elapsed time" + at);
        assertEquals(expectedTick.deltaTime(), published.tick().deltaTime(), "delta" + at);
        assertEquals(declared, List.copyOf(published.rooms().keySet()),
                "the rooms, in declaration order," + at);
        assertEquals(declared, List.copyOf(referenceCaptures.keySet()),
                "the reference rooms, in declaration order," + at);

        for (RoomCode code : declared) {
            DatacenterSimulationStepSnapshot expected = referenceCaptures.get(code);
            DatacenterSimulationStepSnapshot actual = published.findRoom(code)
                    .orElseThrow(() -> new AssertionError("room '" + code.value() + "' is missing" + at));
            assertEquals(expectedTick.index(), actual.tickIndex(), "room '" + code.value() + "'" + at);
            assertEquals(dump(expected), dump(actual),
                    "room '" + code.value() + "' does not match its reference session" + at);
        }

        SiteOperationalSnapshot expectedAggregate = SiteOperationalSnapshot.of(referenceCaptures);
        assertEquals(expectedAggregate.electrical(), published.operational().electrical(),
                "the electrical group" + at);
        assertEquals(expectedAggregate.servers(), published.operational().servers(),
                "the server group" + at);
        assertEquals(expectedAggregate.cooling(), published.operational().cooling(),
                "the cooling group" + at);

        // Two figures derived by hand, so the comparison above is not only the aggregator against
        // itself: the installed servers of the site are the sum of its rooms', exactly, and so is the
        // effective IT power, within the tolerance two summation orders allow.
        long installed = 0L;
        double itPowerWatts = 0.0;
        for (RoomCode code : declared) {
            for (RackOperationalSnapshot rack
                    : referenceCaptures.get(code).operationalSnapshot().racks().values())
                installed += rack.installedServerCount();
            itPowerWatts += referenceCaptures.get(code).operationalSnapshot().currentItPowerWatts();
        }
        assertEquals(installed, published.operational().servers().installedServerCount(),
                "the installed servers of the site" + at);
        assertEquals(itPowerWatts, published.operational().electrical().currentItPowerWatts(),
                Math.abs(itPowerWatts) * SUMMATION_TOLERANCE, "the effective IT power of the site" + at);
    }

    // 1. The checked-in distributed scenario, against reference sessions

    @Test
    void shouldPublishWhatIndependentReferenceSessionsProduceOverSeveralTicks() {
        DatacenterSiteDefinition site = scenario();
        List<RoomCode> declared = List.of(ROOM_01, ROOM_02);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(SEED));
        Map<RoomCode, RoomSimulationSession> reference = reference(scenario(), STEP);

        for (long index = 1; index <= 4; index++) {
            assertEquals(tickAt(index, STEP), coordinator.step(), "tick " + index);
            Map<RoomCode, DatacenterSimulationStepSnapshot> expected = advanceAndCapture(reference);
            assertPublicationMatches(coordinator.lastSnapshot().orElseThrow(), expected, declared,
                    tickAt(index, STEP));
        }
    }

    @Test
    void shouldDistinguishTheRoomsSoThatASwapOfTheSameTickWouldBeCaught() {
        // The two rooms of this scenario repeat rack locations and column codes on purpose, so a
        // snapshot built from the wrong session would still look structurally plausible. What makes a
        // swap detectable is that their captures differ in value, which is what the comparison above
        // relies on; this pins that premise instead of assuming it.
        DatacenterSiteDefinition site = scenario();
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(SEED));
        Map<RoomCode, RoomSimulationSession> reference = reference(scenario(), STEP);
        coordinator.step();
        Map<RoomCode, DatacenterSimulationStepSnapshot> expected = advanceAndCapture(reference);
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();

        Set<RackLocation> first = rackLocationsOf(reference.get(ROOM_01));
        Set<RackLocation> second = rackLocationsOf(reference.get(ROOM_02));
        assertFalse(first.stream().noneMatch(second::contains),
                "the scenario must repeat rack locations between its rooms");

        // Same tick, different contents: each room matches its own reference and no other.
        assertEquals(dump(expected.get(ROOM_01)), dump(published.rooms().get(ROOM_01)));
        assertEquals(dump(expected.get(ROOM_02)), dump(published.rooms().get(ROOM_02)));
        assertNotEquals(dump(expected.get(ROOM_02)), dump(published.rooms().get(ROOM_01)),
                "a capture filed under the wrong room would fail the per-room comparison");
        assertNotEquals(dump(expected.get(ROOM_01)), dump(published.rooms().get(ROOM_02)));
        assertEquals(published.rooms().get(ROOM_01).tickIndex(),
                published.rooms().get(ROOM_02).tickIndex(),
                "and the tick alone would not have told them apart");
    }

    // 2. A site of mixed routes: known capacity and absent dependent energies

    @Test
    void shouldPublishASiteWithACoupledAndAnUncoupledRoomKeepingItsAbsences() {
        DatacenterSiteDefinition site = mixedRouteSite();
        List<RoomCode> declared = List.of(MIXED_COUPLED, MIXED_UNCOUPLED);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(SEED));
        Map<RoomCode, RoomSimulationSession> reference = reference(mixedRouteSite(), STEP);

        for (long index = 1; index <= 2; index++) {
            assertEquals(tickAt(index, STEP), coordinator.step(), "tick " + index);
            Map<RoomCode, DatacenterSimulationStepSnapshot> expected = advanceAndCapture(reference);
            DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
            assertPublicationMatches(published, expected, declared, tickAt(index, STEP));

            String at = " at tick " + index;
            // The two routes really are different, which is what makes the absences meaningful.
            assertTrue(published.rooms().get(MIXED_COUPLED).facilityEnergySnapshot().isPresent(), at);
            assertTrue(published.rooms().get(MIXED_UNCOUPLED).facilityEnergySnapshot().isEmpty(),
                    "the uncoupled room keeps no electrical ledger" + at);
            assertTrue(published.rooms().get(MIXED_UNCOUPLED).rackCoolingSnapshot().isEmpty(), at);

            // Capacity is known for the site; the energy that depends on the missing ledger is absent,
            // and absent is not zero.
            SiteOperationalSnapshot aggregate = published.operational();
            assertTrue(aggregate.cooling().hasCapacity(), "the site knows its cooling capacity" + at);
            assertTrue(aggregate.cooling().usedCoolingCapacityWatts().orElseThrow() > 0.0, at);
            assertTrue(aggregate.electrical().hasCoolingPower(), "both rooms report cooling power" + at);
            assertFalse(aggregate.electrical().hasAccumulatedCoolingEnergy(),
                    "one room keeps no facility ledger, so the site accumulates none" + at);
            assertTrue(Double.isNaN(aggregate.electrical().consumedCoolingEnergyWh()), at);
            assertTrue(Double.isNaN(aggregate.electrical().energyPue()),
                    "an absent contribution leaves its ratio absent, not 1.0" + at);
            assertFalse(Double.isNaN(aggregate.electrical().pue()), "the power ratio is still usable" + at);
        }
    }

    // 3. Declaration order, repeated locations and a fractional step

    @Test
    void shouldPublishAFractionalStepSiteDeclaredOutOfAlphabeticalOrder() {
        DatacenterSiteDefinition site = reScopedSite("ROOM-Z", "ROOM-M", "ROOM-A");
        List<RoomCode> declared =
                List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-M"), new RoomCode("ROOM-A"));
        StageProbe stages = new StageProbe();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site, FRACTIONAL_STEP, RoomSeedPolicy.of(SEED), stages);
        Map<RoomCode, RoomSimulationSession> reference =
                reference(reScopedSite("ROOM-Z", "ROOM-M", "ROOM-A"), FRACTIONAL_STEP);

        for (long index = 1; index <= 3; index++) {
            assertEquals(tickAt(index, FRACTIONAL_STEP), coordinator.step(), "tick " + index);
            assertPublicationMatches(coordinator.lastSnapshot().orElseThrow(),
                    advanceAndCapture(reference), declared, tickAt(index, FRACTIONAL_STEP));
        }
        assertEquals(Duration.ofMillis(4_500), coordinator.lastCompletedTick().elapsedTime(),
                "three fractional steps accumulate exactly");

        // Captured in declaration order, once per room and tick, and assembled after the last one.
        assertEquals(List.of(
                "capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1",
                "capture:ROOM-Z@2", "capture:ROOM-M@2", "capture:ROOM-A@2", "assembly@2",
                "capture:ROOM-Z@3", "capture:ROOM-M@3", "capture:ROOM-A@3", "assembly@3"),
                stages.stages());
        assertEquals(declared, coordinator.roomCodes(), "advancing reorders nothing");
    }

    // 4. Retention across advances, failure and restart, and reading without consequences

    @Test
    void shouldLetTheConsumerKeepEarlierSnapshotsWhileOnlyTheLastOneIsRetainedHere() {
        DatacenterSiteDefinition site = scenario();
        ReadProbe reads = new ReadProbe();
        StageProbe stages = new StageProbe();
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site, STEP, RoomSeedPolicy.of(SEED), reads, stages);

        // Control values taken at the moment each snapshot was published.
        List<DatacenterSiteSnapshot> kept = new ArrayList<>();
        List<String> whenTaken = new ArrayList<>();
        for (long index = 1; index <= 3; index++) {
            coordinator.step();
            DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
            kept.add(published);
            whenTaken.add(dump(published));
            // Interleaved reads: the same instance, and nothing read or captured by asking.
            Map<String, Integer> readsBefore = reads.reads();
            List<String> stagesBefore = stages.stages();
            for (int query = 0; query < 3; query++) {
                assertSame(published, coordinator.lastSnapshot().orElseThrow(), "tick " + index);
                coordinator.lastCompletedTick();
                coordinator.state();
                coordinator.roomCodes();
            }
            assertEquals(readsBefore, reads.reads(), "querying read a sample at tick " + index);
            assertEquals(stagesBefore, stages.stages(),
                    "querying took a capture or aggregated again at tick " + index);
        }
        assertEquals(3, kept.stream().distinct().count(), "three different publications");
        assertSame(kept.getLast(), coordinator.lastSnapshot().orElseThrow(),
                "only the last one is retained here");

        // A failure after every room advanced: the retained pair survives it untouched.
        DatacenterSiteCoordinator failing = new DatacenterSiteCoordinator(site, STEP,
                RoomSeedPolicy.of(SEED), new SitePublicationObserver() {

                    @Override
                    public void beforeAssembly(SimulationTick tick) {
                        if (tick.index() == 2L) throw new IllegalStateException("induced at the assembly");
                    }
                });
        failing.step();
        DatacenterSiteSnapshot beforeFailure = failing.lastSnapshot().orElseThrow();
        String beforeFailureDump = dump(beforeFailure);
        assertThrows(DatacenterSiteCoordinationException.class, failing::step);
        assertSame(beforeFailure, failing.lastSnapshot().orElseThrow());
        assertEquals(beforeFailureDump, dump(beforeFailure));
        failing.restart();
        assertEquals(Optional.empty(), failing.lastSnapshot(), "a rebuild publishes nothing");
        assertEquals(beforeFailureDump, dump(beforeFailure), "what the caller kept is still intact");

        // Everything kept above still describes its own step, after three more advances.
        for (long index = 4; index <= 6; index++) coordinator.step();
        for (int index = 0; index < kept.size(); index++) {
            assertEquals(index + 1L, kept.get(index).tick().index(), "snapshot " + (index + 1));
            assertEquals(whenTaken.get(index), dump(kept.get(index)), "snapshot " + (index + 1));
        }
        assertEquals(6L, coordinator.lastSnapshot().orElseThrow().tick().index());

        // An independent coordinator, same arguments, reproduces the same publications.
        DatacenterSiteCoordinator other =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(SEED));
        for (int index = 0; index < kept.size(); index++) {
            other.step();
            DatacenterSiteSnapshot replayed = other.lastSnapshot().orElseThrow();
            assertNotSame(kept.get(index), replayed);
            assertEquals(whenTaken.get(index), dump(replayed), "publication " + (index + 1));
        }
    }

    // Site builders

    /**
     * A site of two real rooms on different routes, re-scoped in memory from a checked-in valid room.
     *
     * <p>Both are the second room of {@code datacenter-multiroom.json}, whose cooling units start
     * enabled and report real electrical power and real allocated capacity. One keeps that room's
     * coupled thermal pipeline and its dedicated rack unit; the other drops both, which leaves it
     * without an electrical ledger. No distributed JSON is edited.
     */
    private static DatacenterSiteDefinition mixedRouteSite() {
        DatacenterDefinition base = scenario().rooms().get(1).definition();
        return new DatacenterSiteDefinition("mixed routes site", List.of(
                reScoped(base, MIXED_COUPLED.value(), true),
                reScoped(base, MIXED_UNCOUPLED.value(), false)));
    }

    /** The checked-in coupled room under several codes, which repeats every local location. */
    private static DatacenterSiteDefinition reScopedSite(String... roomCodes) {
        DatacenterDefinition base = scenario().rooms().get(1).definition();
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : roomCodes) rooms.add(reScoped(base, code, true));
        return new DatacenterSiteDefinition("re-scoped site", rooms);
    }

    /** The same room under another code, with or without its coupled thermal pipeline. */
    private static RoomScopedDatacenterDefinition reScoped(DatacenterDefinition base, String code,
            boolean coupled) {
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(
                base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code, code),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy()));
    }

    private static Set<RackLocation> rackLocationsOf(RoomSimulationSession session) {
        return session.datacenter().getRacks().stream()
                .map(Rack::getLocation)
                .collect(Collectors.toUnmodifiableSet());
    }
}

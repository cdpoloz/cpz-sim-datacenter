package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.AisleTemperatureToRackTemperatureInputSource;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.NoiseServerPowerInputSource;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.RackPowerToServerPowerInputSource;
import com.cpz.sim.datacenter.input.SimulatedRackTemperatureInputSource;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A site of one room publishes the step the traditional consumer of that room records.
 *
 * <p>This is MS05g.1. The two sides are built from the same file and share nothing else. The
 * reference is {@link TraditionalRoomReference}: a model, an engine, a composition, input sources
 * and a {@code DatacenterSimulationHistoryRecorder} of its own, assembled exactly as a single-room
 * consumer already assembled them. The side under test is a real
 * {@link DatacenterSiteCoordinator}, driven only through {@link DatacenterSiteCoordinator#step()},
 * {@link DatacenterSiteCoordinator#lastCompletedTick()} and
 * {@link DatacenterSiteCoordinator#lastSnapshot()}; its sessions are never touched, and no
 * expectation is ever produced from what it published.
 *
 * <p><b>The limit of this comparison.</b> Both sides compose the tick and capture it with the same
 * production code — {@code DatacenterSimulationCompositionFactory} and the four snapshot providers —
 * because that is what being equivalent means here. What is proved is that a site <em>drives</em>
 * that machinery exactly as the traditional path does: same configuration, same effective seed, same
 * clock, same number of reads, same published value. Whether the machinery itself computes the right
 * physics is the subject of the F05, F06 and F07 suites and is not re-proved here.
 *
 * @author CPZ
 */
class DatacenterSiteSingleRoomEquivalenceTest {

    /** Effective seed of the room: used literally on both sides, never derived. */
    private static final long ROOM_SEED = 20261217L;

    /** Global seed of the site, deliberately different from the effective one. */
    private static final long GLOBAL_SEED = 987_654_321L;

    private static final int TICKS = 4;

    @TempDir
    Path directory;

    // The matrix

    @Test
    void shouldPublishWhatTheTraditionalRecorderRecordsOnEveryAdmittedShape() throws IOException {
        for (SingleRoomSiteScenario scenario : SingleRoomSiteScenario.matrix())
            compare(scenario, Seeding.OVERRIDE);
    }

    /**
     * The same equivalence when the site derives the seed instead of being told it.
     *
     * <p>The reference is given {@link RoomSeedPolicy#derive(long, String)} of the same global seed
     * and the same room code — a value computed without running anything — and the site is given a
     * policy with no override at all. Both noise-driven modes are covered; a temperature-driven room
     * reads no seeded source, so the distinction does not apply to it.
     */
    @Test
    void shouldPublishTheSameStepWhenTheSeedIsDerivedInsteadOfOverridden() throws IOException {
        for (SingleRoomSiteScenario scenario : SingleRoomSiteScenario.matrix()) {
            if (scenario.mode() == DatacenterDataInputMode.TEMPERATURE_DRIVEN) continue;
            compare(scenario, Seeding.DERIVED);
        }
    }

    // Seeds

    /**
     * A derived seed is not the global seed, and an override is not the derived seed.
     *
     * <p>Confusing the two is the mistake this whole comparison would otherwise hide, so the series
     * they produce are also required to differ on a noise-driven room: if they did not, the matrix
     * above would pass whichever seed reached the site.
     */
    @Test
    void shouldNotConfuseTheGlobalSeedWithTheEffectiveRoomSeed() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled");
        RoomCode code = scenario.expectedRoomCode();
        long derived = RoomSeedPolicy.derive(GLOBAL_SEED, code.value());

        assertNotEquals(GLOBAL_SEED, derived, "a derived seed must not be the global seed");
        assertNotEquals(ROOM_SEED, derived, "the chosen override must not coincide with the derived seed");
        assertEquals(derived, RoomSeedPolicy.of(GLOBAL_SEED).seedFor(code));
        assertEquals(ROOM_SEED, RoomSeedPolicy.of(GLOBAL_SEED, Map.of(code, ROOM_SEED)).seedFor(code));

        // The series really do differ, so an effective seed cannot be swapped unnoticed.
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(files.traditional());
        RoomScopedDatacenterDefinition room = scoped(definition);
        assertNotEquals(firstDump(room, scenario.step(), ROOM_SEED),
                firstDump(room, scenario.step(), derived),
                "this route must be sensitive to its seed for the comparison to mean anything");
        assertNotEquals(firstDump(room, scenario.step(), ROOM_SEED),
                firstDump(room, scenario.step(), GLOBAL_SEED),
                "this route must distinguish the global seed from the effective one");
    }

    // Room identity

    /**
     * The declared room code survives, and {@code ROOM-01} appears only where none was declared.
     *
     * <p>Both readings come from the same bytes: a traditional file read as a site, and — for the
     * site-format scenario — the same room body wrapped in a {@code rooms} array.
     */
    @Test
    void shouldKeepTheDeclaredRoomCodeAndFallBackOnlyWhenNoneIsDeclared() throws IOException {
        for (SingleRoomSiteScenario scenario : SingleRoomSiteScenario.matrix()) {
            SingleRoomSiteScenario.Files files = scenario.write(directory);
            DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(files.traditional());
            DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(files.site());

            assertEquals(1, site.roomCount(), scenario.id());
            RoomCode expected = scenario.expectedRoomCode();
            assertEquals(List.of(expected),
                    site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList(),
                    scenario.id());
            assertTrue(site.findRoom(expected).isPresent(), scenario.id());

            if (scenario.reliesOnTheFallbackCode()) {
                assertNull(definition.layout().room(), scenario.id()
                        + ": the traditional file must declare no room for the fallback to be the only source");
                assertEquals(SingleRoomSiteScenario.FALLBACK_ROOM_CODE, expected.value(), scenario.id());
            } else {
                assertEquals(scenario.declaredRoomCode(), definition.layout().room().code(), scenario.id());
                assertEquals(scenario.declaredRoomCode(), expected.value(), scenario.id());
            }
        }
    }

    /** A site that declares its own code keeps it, and the fallback never overwrites it. */
    @Test
    void shouldKeepASiteFormatRoomCodeThatIsNotTheFallback() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-coupled-site-format");
        SingleRoomSiteScenario.Files files = scenario.write(directory);

        assertFalse(files.sharesOneFile(), "a site-format scenario writes its own rooms file");
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(files.site());
        RoomCode declared = new RoomCode(SingleRoomSiteScenario.DISTINCT_ROOM_CODE);

        assertEquals(SingleRoomSiteScenario.SITE_NAME, site.name());
        assertEquals(List.of(declared),
                site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
        assertNotEquals(SingleRoomSiteScenario.FALLBACK_ROOM_CODE, declared.value());
        assertTrue(site.findRoom(new RoomCode(SingleRoomSiteScenario.FALLBACK_ROOM_CODE)).isEmpty());
    }

    /**
     * The identity added to scope a traditional definition changes nothing that simulates.
     *
     * <p>Two references built from the same definition, normalised with two unrelated room codes,
     * produce the very same step: the room code reaches the seed policy of a site and the index of a
     * snapshot, and nothing else. This is what makes the normalisation an admissible adaptation
     * rather than a second configuration.
     */
    @Test
    void shouldNotLetTheNormalisedRoomIdentityReachTheSimulation() throws IOException {
        SingleRoomSiteScenario scenario = scenarioNamed("utilization-legacy-without-room");
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(files.traditional());
        assertNull(definition.layout().room());

        DatacenterDefinition named = SingleRoomSiteScenario.withRoomIdentity(definition, "ROOM-ONE", "one");
        DatacenterDefinition renamed = SingleRoomSiteScenario.withRoomIdentity(definition, "ROOM-TWO", "two");

        // Adding an identity and taking it away again is the identity on every other component.
        assertEquals(definition, SingleRoomSiteScenario.withoutRoomIdentity(named));
        assertEquals(definition, SingleRoomSiteScenario.withoutRoomIdentity(renamed));
        assertNotEquals(named, renamed);

        assertEquals(firstDump(new RoomScopedDatacenterDefinition(named), scenario.step(), ROOM_SEED),
                firstDump(new RoomScopedDatacenterDefinition(renamed), scenario.step(), ROOM_SEED));
    }

    // Branches

    /** The two admitted temperature granularities select two different input sources. */
    @Test
    void shouldSelectTheInputSourceEachGranularityDeclares() throws IOException {
        DatacenterDefinition rack = definitionOf(scenarioNamed("temperature-legacy"));
        DatacenterDefinition aisle = definitionOf(scenarioNamed("temperature-aisle-legacy"));

        assertEquals(TemperatureInputGranularity.RACK, rack.temperatureInputGranularity());
        assertEquals(TemperatureInputGranularity.AISLE, aisle.temperatureInputGranularity());
        assertInstanceOf(SimulatedRackTemperatureInputSource.class,
                new TemperatureInputSourceFactory().create(rack));
        assertInstanceOf(AisleTemperatureToRackTemperatureInputSource.class,
                new TemperatureInputSourceFactory().create(aisle));
    }

    // Machinery

    /** Which seed each side is given, and how. */
    private enum Seeding {

        /** The site is told the seed for this room; its global seed is a different value. */
        OVERRIDE,

        /** The site derives the seed from its global one; the reference is given that derivation. */
        DERIVED;

        long seedFor(RoomCode room) {
            return this == OVERRIDE ? ROOM_SEED : RoomSeedPolicy.derive(GLOBAL_SEED, room.value());
        }

        RoomSeedPolicy policyFor(RoomCode room) {
            return this == OVERRIDE
                    ? RoomSeedPolicy.of(GLOBAL_SEED, Map.of(room, ROOM_SEED))
                    : RoomSeedPolicy.of(GLOBAL_SEED);
        }
    }

    private void compare(SingleRoomSiteScenario scenario, Seeding seeding) throws IOException {
        SingleRoomSiteScenario.Files files = scenario.write(directory);
        JsonDatacenterConfigLoader loader = new JsonDatacenterConfigLoader();
        DatacenterDefinition definition = loader.load(files.traditional());
        DatacenterSiteDefinition site = loader.loadSite(files.site());

        RoomCode code = scenario.expectedRoomCode();
        long effectiveSeed = seeding.seedFor(code);
        String variant = scenario.id() + " [" + seeding + ", seed " + effectiveSeed + "]";

        // The site really is the single room this scenario describes.
        assertEquals(1, site.roomCount(), variant);
        assertTrue(site.findRoom(code).isPresent(), variant);
        assertEquals(effectiveSeed, seeding.policyFor(code).seedFor(code), variant);

        TraditionalRoomReference reference =
                TraditionalRoomReference.of(scoped(definition), scenario.step(), effectiveSeed);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, scenario.step(), seeding.policyFor(code));

        assertDeclaredBranch(scenario, definition, reference, variant);
        assertAtOrigin(coordinator, scenario, code, variant);

        for (int tick = 1; tick <= TICKS; tick++) {
            String where = variant + " room '" + code.value() + "' at tick " + tick;

            // Advancing the reference leaves the site exactly where it was.
            SimulationTick publishedBefore = coordinator.lastCompletedTick();
            DatacenterSimulationStepSnapshot recorded = reference.step();
            assertEquals(publishedBefore, coordinator.lastCompletedTick(),
                    "the site must not follow the reference engine, " + where);
            assertEquals(tick, reference.history().size(),
                    "the reference history must receive exactly one step per tick, " + where);

            // Advancing the site leaves the reference exactly where it was.
            SimulationTick referenceBefore = reference.currentTick();
            SimulationTick produced = coordinator.step();
            assertEquals(referenceBefore, reference.currentTick(),
                    "the reference engine must not follow the site, " + where);

            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state(), where);
            assertEquals(referenceBefore, produced, where);
            assertEquals(produced, coordinator.lastCompletedTick(), where);
            assertEquals(tick, produced.index(), where);
            assertEquals(scenario.step(), produced.deltaTime(), where);
            assertEquals(scenario.step().multipliedBy(tick), produced.elapsedTime(), where);

            DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
            assertSame(snapshot, coordinator.lastSnapshot().orElseThrow(),
                    "a repeated query must hand back the very same published value, " + where);
            assertEquals(produced, snapshot.tick(), where);
            assertEquals(Set.of(code), snapshot.rooms().keySet(), where);

            DatacenterSimulationStepSnapshot published = snapshot.findRoom(code).orElseThrow();
            assertSame(published, snapshot.rooms().get(code), where);
            assertSame(published, coordinator.lastSnapshot().orElseThrow().findRoom(code).orElseThrow(),
                    "a repeated lookup must hand back the very same step, " + where);

            SingleRoomEquivalence.assertSameStep(recorded, published, where);
            assertNotSame(recorded, published, where);
            assertPublishedShape(scenario, definition, published, tick, where);
            assertTrue(coordinator.lastFailure().isEmpty(), where);
            assertTrue(coordinator.lastRestartFailure().isEmpty(), where);
        }

        // Both sides ran the same number of ticks and ended on the same logical time.
        assertEquals(reference.currentTick(), coordinator.lastCompletedTick(), variant);
        assertEquals(TICKS, reference.history().size(), variant);
    }

    /** Checks the site as the constructor leaves it: ready, at the origin, with nothing published. */
    private static void assertAtOrigin(DatacenterSiteCoordinator coordinator,
            SingleRoomSiteScenario scenario, RoomCode code, String variant) {
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(), variant);
        assertEquals(new SimulationTick(0L, Duration.ZERO, scenario.step()),
                coordinator.lastCompletedTick(), variant);
        assertTrue(coordinator.lastSnapshot().isEmpty(), variant);
        assertEquals(List.of(code), coordinator.roomCodes(), variant);
        assertTrue(coordinator.lastFailure().isEmpty(), variant);
        assertTrue(coordinator.lastRestartFailure().isEmpty(), variant);
    }

    /** Checks that the configuration and the sources are the ones the scenario intended to exercise. */
    private static void assertDeclaredBranch(SingleRoomSiteScenario scenario,
            DatacenterDefinition definition, TraditionalRoomReference reference, String variant) {
        assertEquals(scenario.mode(), definition.dataInputMode(), variant);
        assertEquals(scenario.powerGranularity(), definition.powerInputGranularity(), variant);
        assertEquals(scenario.temperatureGranularity(), definition.temperatureInputGranularity(), variant);
        assertEquals(scenario.coupledRoom(), definition.roomAirTemperature() != null, variant);
        assertEquals(scenario.coupledRoom(), definition.rackCooling() != null,
                variant + ": dedicated rack cooling only exists on the coupled route");

        RoomInputSources sources = reference.sources();
        assertEquals(scenario.mode() == DatacenterDataInputMode.UTILIZATION_DRIVEN,
                sources.workloadSource() != null, variant);
        assertEquals(scenario.mode() == DatacenterDataInputMode.POWER_DRIVEN,
                sources.serverPowerInputSource() != null, variant);
        if (scenario.mode() != DatacenterDataInputMode.POWER_DRIVEN) return;
        if (scenario.powerGranularity() == PowerInputGranularity.SERVER)
            assertInstanceOf(NoiseServerPowerInputSource.class, sources.serverPowerInputSource(), variant);
        else
            assertInstanceOf(RackPowerToServerPowerInputSource.class, sources.serverPowerInputSource(),
                    variant);
    }

    /** Checks that what the site published covers the whole step the scenario declared. */
    private static void assertPublishedShape(SingleRoomSiteScenario scenario,
            DatacenterDefinition definition, DatacenterSimulationStepSnapshot published, int tick,
            String where) {
        assertEquals(tick, (int) published.tickIndex(), where);
        assertEquals(scenario.step().toMillis() * tick / 1000.0, published.elapsedSeconds(), where);
        assertEquals(published.tickIndex(), published.energySnapshot().tickIndex(), where);
        assertEquals(published.tickIndex(), published.temperatureSnapshot().tickIndex(), where);
        assertEquals(published.tickIndex(), published.healthSnapshot().tickIndex(), where);
        assertEquals(published.tickIndex(), published.operationalSnapshot().tickIndex(), where);

        Set<String> declaredAisles = definition.layout().hotAisles().stream()
                .map(HotAisleDefinition::code).collect(Collectors.toUnmodifiableSet());
        assertEquals(declaredAisles, published.operationalSnapshot().serverGroups().keySet(), where);
        assertEquals(definition.servers().size(), published.energySnapshot().servers().size(), where);
        assertEquals(definition.layout().racks().size(), published.operationalSnapshot().racks().size(),
                where);

        assertTrue(published.hasCoolingSnapshot(), where);
        assertEquals(scenario.coupledRoom(), published.coupledThermalSnapshot().isPresent(), where);
        assertEquals(scenario.coupledRoom(), published.hasRackCoolingSnapshot(), where);
        assertEquals(scenario.coupledRoom(), published.facilityEnergySnapshot().isPresent(), where);
        assertEquals(scenario.coupledRoom(),
                published.operationalSnapshot().roomAirSnapshot().isPresent(), where);
    }

    // Small helpers

    private static SingleRoomSiteScenario scenarioNamed(String id) {
        return SingleRoomSiteScenario.matrix().stream().filter(scenario -> scenario.id().equals(id))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + id));
    }

    private DatacenterDefinition definitionOf(SingleRoomSiteScenario scenario) throws IOException {
        return new JsonDatacenterConfigLoader().load(scenario.write(directory).traditional());
    }

    /** Scopes a traditional definition, normalising its identity only when the file declares none. */
    private static RoomScopedDatacenterDefinition scoped(DatacenterDefinition definition) {
        return SingleRoomSiteScenario.scoped(definition, SingleRoomSiteScenario.FALLBACK_ROOM_CODE);
    }

    /** Runs one reference tick and dumps it, which is enough to tell two input series apart. */
    private static String firstDump(RoomScopedDatacenterDefinition room, Duration step, long seed) {
        return StepSnapshotDump.of(TraditionalRoomReference.of(room, step, seed).step());
    }
}

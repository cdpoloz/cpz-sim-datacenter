package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.workload.NoiseWorkloadSource;
import com.cpz.sim.datacenter.workload.ScaledWorkloadSource;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationTick;
import com.cpz.utils.noise.FractalNoise;
import com.cpz.utils.noise.PerlinNoise;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class RoomInputSourceFactoryTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofMinutes(1);
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final RoomCode ROOM_B = new RoomCode("ROOM-B");

    private final RoomInputSourceFactory factory = new RoomInputSourceFactory();

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    /** Rebuilds the base definition with a room code, a mode, a granularity and optional workload factors. */
    private static DatacenterDefinition definition(
            String roomCode,
            DatacenterDataInputMode mode,
            PowerInputGranularity powerGranularity,
            TemperatureInputGranularity temperatureGranularity,
            Float workloadFactor
    ) {
        DatacenterDefinition base = base();
        boolean coupled = mode != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        List<ServerDefinition> servers = base.servers();
        if (workloadFactor != null) {
            List<ServerDefinition> scaled = new ArrayList<>();
            for (ServerDefinition server : base.servers())
                scaled.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                        server.modelCode(), server.status(), server.role(), workloadFactor));
            servers = List.copyOf(scaled);
        }
        return new DatacenterDefinition(
                base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), servers, base.temperature(), base.health(), base.cooling(),
                mode, powerGranularity, temperatureGranularity,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    private static DatacenterDefinition utilization(String roomCode) {
        return definition(roomCode, DatacenterDataInputMode.UTILIZATION_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, null);
    }

    private static DatacenterDefinition power(String roomCode, PowerInputGranularity granularity) {
        return definition(roomCode, DatacenterDataInputMode.POWER_DRIVEN,
                granularity, TemperatureInputGranularity.RACK, null);
    }

    private static DatacenterDefinition temperature(String roomCode, TemperatureInputGranularity granularity) {
        return definition(roomCode, DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                PowerInputGranularity.SERVER, granularity, null);
    }

    private static RoomScopedDatacenterDefinition room(DatacenterDefinition definition) {
        return new RoomScopedDatacenterDefinition(definition);
    }

    private static Datacenter model(DatacenterDefinition definition) {
        return new DatacenterFactory().create(definition);
    }

    private static SimulationTick tick(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** Reads the real workload series of every server over several ticks. */
    private static List<Double> workloadSeries(WorkloadSource source, Datacenter datacenter, int ticks) {
        List<Double> series = new ArrayList<>();
        for (int index = 1; index <= ticks; index++)
            for (Server server : datacenter.getServers()) series.add(source.getUtilization(server, tick(index)));
        return series;
    }

    /** Reads the real power series of every server over several ticks. */
    private static List<Double> powerSeries(ServerPowerInputSource source, Datacenter datacenter, int ticks) {
        List<Double> series = new ArrayList<>();
        for (int index = 1; index <= ticks; index++)
            for (Server server : datacenter.getServers()) series.add(source.currentPowerWatts(server, tick(index)));
        return series;
    }

    // 2. Reproducibility and independence between rooms

    @Test
    void shouldReproduceTheSameWorkloadSeriesWhenRebuildingTheSameRoom() {
        DatacenterDefinition definition = utilization("ROOM-A");
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        Datacenter firstModel = model(definition);
        Datacenter secondModel = model(definition);
        List<Double> first = workloadSeries(
                factory.create(room(definition), firstModel, policy).workloadSource(), firstModel, 4);
        List<Double> second = workloadSeries(
                factory.create(room(definition), secondModel, policy).workloadSource(), secondModel, 4);

        assertEquals(first, second);
        assertTrue(first.size() >= 8 * 4);
    }

    @Test
    void shouldProduceDifferentWorkloadSeriesForRoomsThatDifferOnlyInCode() {
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        DatacenterDefinition a = utilization("ROOM-A");
        DatacenterDefinition b = utilization("ROOM-B");
        Datacenter modelA = model(a);
        Datacenter modelB = model(b);

        List<Double> seriesA = workloadSeries(factory.create(room(a), modelA, policy).workloadSource(), modelA, 6);
        List<Double> seriesB = workloadSeries(factory.create(room(b), modelB, policy).workloadSource(), modelB, 6);

        assertEquals(seriesA.size(), seriesB.size());
        assertNotEquals(seriesA, seriesB, "different derived seeds must change the series somewhere");
    }

    @Test
    void shouldProduceDifferentPowerSeriesForBothGranularities() {
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        for (PowerInputGranularity granularity : PowerInputGranularity.values()) {
            DatacenterDefinition a = power("ROOM-A", granularity);
            DatacenterDefinition b = power("ROOM-B", granularity);
            Datacenter modelA = model(a);
            Datacenter modelB = model(b);

            List<Double> seriesA =
                    powerSeries(factory.create(room(a), modelA, policy).serverPowerInputSource(), modelA, 5);
            List<Double> seriesB =
                    powerSeries(factory.create(room(b), modelB, policy).serverPowerInputSource(), modelB, 5);

            assertNotEquals(seriesA, seriesB, granularity.name());
            // Rebuilding the same room reproduces its own series.
            Datacenter again = model(a);
            assertEquals(seriesA,
                    powerSeries(factory.create(room(a), again, policy).serverPowerInputSource(), again, 5),
                    granularity.name());
        }
    }

    @Test
    void shouldKeepARoomStableWhateverTheSiteAroundItDoes() {
        DatacenterDefinition b = utilization("ROOM-B");
        Datacenter modelB = model(b);
        List<Double> alone = workloadSeries(
                factory.create(room(b), modelB, RoomSeedPolicy.of(1234L)).workloadSource(), modelB, 4);

        // Reversing the declaration order, adding a third room or changing another room's override
        // cannot reach ROOM-B, because its seed depends only on the global seed and on its own code.
        for (RoomSeedPolicy policy : List.of(
                RoomSeedPolicy.of(1234L),
                RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 7L)),
                RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 8L, new RoomCode("ROOM-C"), 9L)))) {
            Datacenter model = model(b);
            assertEquals(alone, workloadSeries(factory.create(room(b), model, policy).workloadSource(), model, 4));
        }
    }

    /** The three modes whose sources consume the seed, each built from a room code. */
    private static List<Map.Entry<String, Function<String, DatacenterDefinition>>> seededModes() {
        return List.of(
                Map.entry("UTILIZATION_DRIVEN", RoomInputSourceFactoryTest::utilization),
                Map.entry("POWER_DRIVEN/SERVER", code -> power(code, PowerInputGranularity.SERVER)),
                Map.entry("POWER_DRIVEN/RACK", code -> power(code, PowerInputGranularity.RACK)));
    }

    /** Reads the real series of a room whatever source its mode supplies. */
    private static List<Double> series(RoomInputSources sources, Datacenter datacenter, int ticks) {
        return sources.workloadSource() != null
                ? workloadSeries(sources.workloadSource(), datacenter, ticks)
                : powerSeries(sources.serverPowerInputSource(), datacenter, ticks);
    }

    /**
     * Building other rooms before or after a room never changes the series that room produces.
     *
     * <p>Each sequence creates fresh models of rooms that differ only in their code, shares one factory
     * and one policy, and really calls {@code create()} for every room in the stated order. The source
     * of {@code ROOM-B} is kept from its own turn and measured once the whole sequence is built, so any
     * state carried between creations would show up as a difference against the isolated reference.</p>
     */
    @Test
    void shouldKeepARoomStableWhateverOrderTheSiteIsBuiltIn() {
        List<List<String>> sequences = List.of(
                List.of("ROOM-A", "ROOM-B"),
                List.of("ROOM-B", "ROOM-A"),
                List.of("ROOM-C", "ROOM-A", "ROOM-B"),
                List.of("ROOM-B", "ROOM-C", "ROOM-A"));

        for (Map.Entry<String, Function<String, DatacenterDefinition>> mode : seededModes()) {
            String modeLabel = mode.getKey();
            Function<String, DatacenterDefinition> definitionOf = mode.getValue();

            // Reference: ROOM-B built on its own, with its own factory and policy.
            DatacenterDefinition referenceDefinition = definitionOf.apply("ROOM-B");
            Datacenter referenceModel = model(referenceDefinition);
            List<Double> reference = series(new RoomInputSourceFactory()
                    .create(room(referenceDefinition), referenceModel, RoomSeedPolicy.of(1234L)), referenceModel, 4);
            assertFalse(reference.isEmpty(), modeLabel);

            for (List<String> order : sequences) {
                String context = modeLabel + " built as " + String.join(" -> ", order);
                RoomInputSourceFactory sharedFactory = new RoomInputSourceFactory();
                RoomSeedPolicy sharedPolicy = RoomSeedPolicy.of(1234L);

                RoomInputSources sourcesOfB = null;
                Datacenter modelOfB = null;
                for (String roomCode : order) {
                    DatacenterDefinition definition = definitionOf.apply(roomCode);
                    Datacenter datacenter = model(definition);
                    RoomInputSources created = sharedFactory.create(room(definition), datacenter, sharedPolicy);
                    if (roomCode.equals("ROOM-B")) {
                        sourcesOfB = created;
                        modelOfB = datacenter;
                    }
                }

                // Same servers in the same order as the reference, then the same series.
                assertEquals(referenceModel.getServers().stream().map(Server::getLocation).toList(),
                        modelOfB.getServers().stream().map(Server::getLocation).toList(), context);
                assertEquals(reference, series(sourcesOfB, modelOfB, 4), context);
            }
        }
    }

    // 3. Deliberately shared seeds

    @Test
    void shouldProduceEqualSeriesFromIndependentSourcesWhenTheSeedIsShared() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
        DatacenterDefinition a = utilization("ROOM-A");
        DatacenterDefinition b = utilization("ROOM-B");
        Datacenter modelA = model(a);
        Datacenter modelB = model(b);

        RoomInputSources sourcesA = factory.create(room(a), modelA, shared);
        RoomInputSources sourcesB = factory.create(room(b), modelB, shared);
        assertNotSame(sourcesA.workloadSource(), sourcesB.workloadSource());

        assertEquals(workloadSeries(sourcesA.workloadSource(), modelA, 5),
                workloadSeries(sourcesB.workloadSource(), modelB, 5));
    }

    @Test
    void shouldKeepSharedSeedSourcesIndependentUnderUnevenConsumption() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
        DatacenterDefinition a = utilization("ROOM-A");
        DatacenterDefinition b = utilization("ROOM-B");
        Datacenter modelA = model(a);
        Datacenter modelB = model(b);
        WorkloadSource sourceA = factory.create(room(a), modelA, shared).workloadSource();
        WorkloadSource sourceB = factory.create(room(b), modelB, shared).workloadSource();

        // Drive A far ahead, interleaving reads, and only then read B.
        Server firstA = modelA.getServers().getFirst();
        Server firstB = modelB.getServers().getFirst();
        List<Double> interleaved = new ArrayList<>();
        for (int index = 1; index <= 20; index++) {
            sourceA.getUtilization(firstA, tick(index));
            if (index % 7 == 0) interleaved.add(sourceB.getUtilization(firstB, tick(index)));
        }

        // An isolated run of B must give the same values at the same ticks.
        Datacenter isolatedModel = model(b);
        WorkloadSource isolated = factory.create(room(b), isolatedModel, shared).workloadSource();
        Server isolatedFirst = isolatedModel.getServers().getFirst();
        List<Double> expected = new ArrayList<>();
        for (int index : List.of(7, 14)) expected.add(isolated.getUtilization(isolatedFirst, tick(index)));

        assertEquals(expected, interleaved, "uneven consumption must not shift the other room's series");
    }

    @Test
    void shouldKeepRackSourcesIndependentIncludingTheirCacheAndReset() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
        DatacenterDefinition a = power("ROOM-A", PowerInputGranularity.RACK);
        DatacenterDefinition b = power("ROOM-B", PowerInputGranularity.RACK);
        Datacenter modelA = model(a);
        Datacenter modelB = model(b);
        ServerPowerInputSource sourceA = factory.create(room(a), modelA, shared).serverPowerInputSource();
        ServerPowerInputSource sourceB = factory.create(room(b), modelB, shared).serverPowerInputSource();
        assertNotSame(sourceA, sourceB);

        List<Double> expectedB = powerSeries(sourceB, modelB, 3);

        // Warm A's per-instance cache over the same ticks and reset it.
        powerSeries(sourceA, modelA, 3);
        sourceA.reset();
        powerSeries(sourceA, modelA, 2);

        // B is unaffected: rebuilt from scratch it still yields the same values.
        Datacenter freshB = model(b);
        assertEquals(expectedB,
                powerSeries(factory.create(room(b), freshB, shared).serverPowerInputSource(), freshB, 3));
        // And the rack split keeps every server of a rack contributing a share of the rack total.
        assertTrue(expectedB.stream().allMatch(value -> value > 0.0));
    }

    /**
     * The cached rack split of one room survives whatever another room does to its own source.
     *
     * <p>Taking a server offline without advancing the tick is the controlled change that makes the
     * cache observable: while the entry of that tick stands, the stored split keeps being served, and
     * only invalidating it recomputes the server as offline. The positive control at the end proves the
     * assertions are not vacuous.</p>
     */
    @Test
    void shouldKeepTheCachedRackSplitOfOneRoomWhileAnotherIsConsumedAndReset() {
        RoomSeedPolicy shared = RoomSeedPolicy.of(1234L, Map.of(ROOM_A, 42L, ROOM_B, 42L));
        DatacenterDefinition a = power("ROOM-A", PowerInputGranularity.RACK);
        DatacenterDefinition b = power("ROOM-B", PowerInputGranularity.RACK);
        Datacenter modelA = model(a);
        Datacenter modelB = model(b);
        ServerPowerInputSource sourceA = factory.create(room(a), modelA, shared).serverPowerInputSource();
        ServerPowerInputSource sourceB = factory.create(room(b), modelB, shared).serverPowerInputSource();
        assertNotSame(sourceA, sourceB);

        SimulationTick observed = tick(3);
        Server serverB = modelB.getServers().stream()
                .filter(server -> server.getStatus() != HardwareStatus.OFFLINE)
                .findFirst().orElseThrow();

        // 1. Reading B at T stores the split of that rack for that tick.
        double originalPowerWatts = sourceB.currentPowerWatts(serverB, observed);
        assertTrue(originalPowerWatts > 0.0, "the observed server must draw power at tick T");

        // 2. The model changes at the same tick; the stored split is still the one served.
        serverB.setStatus(HardwareStatus.OFFLINE);
        assertEquals(originalPowerWatts, sourceB.currentPowerWatts(serverB, observed),
                "a recomputation at tick T would already return 0 W for an offline server");

        // 3. Consuming, resetting and resuming A never reaches the stored split of B.
        powerSeries(sourceA, modelA, 2);
        assertEquals(originalPowerWatts, sourceB.currentPowerWatts(serverB, observed),
                "consuming A must not disturb B");
        sourceA.reset();
        assertEquals(originalPowerWatts, sourceB.currentPowerWatts(serverB, observed),
                "resetting A must not disturb B");
        sourceA.currentPowerWatts(modelA.getServers().getFirst(), tick(5));
        assertEquals(originalPowerWatts, sourceB.currentPowerWatts(serverB, observed),
                "resuming A must not disturb B");

        // 4. Positive control: invalidating B's own cache does change the result.
        sourceB.reset();
        assertEquals(0.0, sourceB.currentPowerWatts(serverB, observed),
                "after its own reset the offline server must be recomputed to 0 W");
    }

    // 4. Equivalence with the traditional direct construction

    @Test
    void shouldMatchTheTraditionalWorkloadConstructionWithTheUiSeed() {
        DatacenterDefinition definition = definition("ROOM-A", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, 1.5f);
        assertEquals(1.5f, definition.servers().getFirst().workloadFactor());

        // Expected series built here, exactly as a traditional single-room consumer does.
        Datacenter expectedModel = model(definition);
        WorkloadSource expected = new ScaledWorkloadSource(
                new NoiseWorkloadSource(new FractalNoise(new PerlinNoise(1234L), 5, 1.0f, 2.0f, 0.5f),
                        0.001, 0.2f, 0.9f),
                new WorkloadFactorProviderFactory().create(definition));

        Datacenter actualModel = model(definition);
        WorkloadSource actual = factory.create(room(definition), actualModel,
                RoomSeedPolicy.of(99L, Map.of(ROOM_A, 1234L))).workloadSource();

        assertEquals(workloadSeries(expected, expectedModel, 5), workloadSeries(actual, actualModel, 5));
    }

    @Test
    void shouldMatchTheTraditionalPowerConstructionWithTheUiSeed() {
        for (PowerInputGranularity granularity : PowerInputGranularity.values()) {
            DatacenterDefinition definition = power("ROOM-A", granularity);

            Datacenter expectedModel = model(definition);
            ServerPowerInputSource expected = new PowerInputSourceFactory().create(definition, expectedModel,
                    new FractalNoise(new PerlinNoise(1234L), 5, 1.0f, 2.0f, 0.5f), 0.001, 0.20, 0.85);

            Datacenter actualModel = model(definition);
            ServerPowerInputSource actual = factory.create(room(definition), actualModel,
                    RoomSeedPolicy.of(99L, Map.of(ROOM_A, 1234L))).serverPowerInputSource();

            assertEquals(powerSeries(expected, expectedModel, 5), powerSeries(actual, actualModel, 5),
                    granularity.name());
        }
    }

    // Shape per mode

    @Test
    void shouldSupplyOnlyTheSourceEachModeRequires() {
        DatacenterDefinition utilization = utilization("ROOM-A");
        RoomInputSources byUtilization =
                factory.create(room(utilization), model(utilization), RoomSeedPolicy.of(1234L));
        assertNotSame(null, byUtilization.workloadSource());
        assertNull(byUtilization.serverPowerInputSource());

        for (PowerInputGranularity granularity : PowerInputGranularity.values()) {
            DatacenterDefinition power = power("ROOM-A", granularity);
            RoomInputSources byPower = factory.create(room(power), model(power), RoomSeedPolicy.of(1234L));
            assertNull(byPower.workloadSource(), granularity.name());
            assertNotSame(null, byPower.serverPowerInputSource());
        }

        for (TemperatureInputGranularity granularity : TemperatureInputGranularity.values()) {
            DatacenterDefinition observed = temperature("ROOM-A", granularity);
            RoomInputSources byTemperature =
                    factory.create(room(observed), model(observed), RoomSeedPolicy.of(1234L));
            assertNull(byTemperature.workloadSource(), granularity.name());
            assertNull(byTemperature.serverPowerInputSource(), granularity.name());
        }
    }

    @Test
    void shouldRejectNullArguments() {
        DatacenterDefinition definition = utilization("ROOM-A");
        Datacenter model = model(definition);
        assertThrows(NullPointerException.class,
                () -> factory.create(null, model, RoomSeedPolicy.of(1234L)));
        assertThrows(NullPointerException.class,
                () -> factory.create(room(definition), null, RoomSeedPolicy.of(1234L)));
        assertThrows(NullPointerException.class,
                () -> factory.create(room(definition), model, (RoomSeedPolicy) null));
    }

    @Test
    void shouldAcceptAnyLongAsAnExplicitSeed() {
        DatacenterDefinition definition = utilization("ROOM-A");
        for (long seed : new long[]{Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE}) {
            Datacenter model = model(definition);
            assertDoesNotThrow(() -> factory.create(room(definition), model, seed));
        }
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.health.HealthThreshold;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerGroupDefinition;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.workload.NoiseWorkloadSource;
import com.cpz.sim.datacenter.workload.ScaledWorkloadSource;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.utils.noise.FractalNoise;
import com.cpz.utils.noise.PerlinNoise;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * One admitted composition of the interactive tick, derived from a checked-in test datacenter.
 *
 * <p>Every scenario is a deterministic variant of
 * {@code src/test/resources/datacenter/composition-datacenter.json}: only the input mode, the
 * telemetry granularities, the optional room-air block and the configured thermal protection
 * change. The room, servers, cooling zones and identifiers stay the same, so a difference between
 * scenarios can only come from the composition itself.</p>
 *
 * <p>The axes follow the F05a matrix, with the same identifiers, so the stage traces recorded here
 * are directly comparable with the ones the UI recorded before the centralization.</p>
 *
 * @author CPZ
 */
final class CompositionScenario {

    /** Base configuration every scenario derives from. */
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    /** Seed of the deterministic workload and power input, as both interactive modes configure it. */
    private static final long NOISE_SEED = 1234L;

    /**
     * Health thresholds that never activate for the inputs these scenarios produce.
     *
     * <p>The health stage republishes hardware status unconditionally, so it is only observable
     * when the published value differs from the current one. Combining these thresholds with
     * {@link Harness#primeHealthStage()} makes that stage visible on every tick without changing
     * any other stage. Threshold behaviour itself is covered by the health tests.</p>
     */
    static final ServerHealthOptions SILENT_HEALTH =
            new ServerHealthOptions(new HealthThreshold(1.0, 0.999), new HealthThreshold(1_000.0, 999.0));

    /** Assembled composition plus the probe that observes its stages. */
    record Harness(
            CompositionScenario scenario,
            DatacenterDefinition definition,
            Datacenter datacenter,
            CompositionStageProbe engine,
            DatacenterSimulationComposition composition,
            DatacenterSimulationHistoryRecorder recorder
    ) {

        /** Advances one tick and captures it, as an interactive consumer does. */
        DatacenterSimulationStepSnapshot step() {
            return recorder.record(engine.step());
        }

        /** Marks every available server so the health stage has something to publish. */
        void primeHealthStage() {
            CompositionScenario.primeHealthStage(datacenter);
        }

        /** Raises the stored temperature of every server without touching any input stage. */
        void primeTemperatures(double celsius) {
            CompositionScenario.primeTemperatures(datacenter, composition.temperatureSystem(), celsius);
        }
    }

    /**
     * Marks every available server so the health stage has something to publish.
     *
     * <p>Only hardware status is touched, and only for servers the health stage owns, so no input,
     * thermal or energy stage observes a different value because of it.</p>
     */
    static void primeHealthStage(Datacenter datacenter) {
        for (Server server : datacenter.getServers()) {
            if (server.getStatus() == HardwareStatus.OFFLINE) continue;
            if (server.getThermalProtectionState() == ThermalProtectionState.SHUTDOWN) continue;
            server.setStatus(HardwareStatus.ALERT);
        }
    }

    /** Raises the stored temperature of every server without touching any input stage. */
    static void primeTemperatures(Datacenter datacenter, TemperatureSystem temperatures, double celsius) {
        datacenter.getServers().forEach(server ->
                temperatures.setTemperatureCelsiusAt(server.getLocation(), celsius));
    }

    private final String id;
    private final DatacenterDataInputMode dataInputMode;
    private final PowerInputGranularity powerInputGranularity;
    private final TemperatureInputGranularity temperatureInputGranularity;
    private final boolean roomAirModel;
    private final boolean thermalProtection;
    private final int expectedSystemCount;
    private final List<String> expectedStages;
    private final Duration tickDuration;

    private CompositionScenario(
            String id,
            DatacenterDataInputMode dataInputMode,
            PowerInputGranularity powerInputGranularity,
            TemperatureInputGranularity temperatureInputGranularity,
            boolean roomAirModel,
            boolean thermalProtection,
            int expectedSystemCount,
            List<String> expectedStages
    ) {
        this(id, dataInputMode, powerInputGranularity, temperatureInputGranularity, roomAirModel,
                thermalProtection, expectedSystemCount, expectedStages, defaultTickDuration());
    }

    private CompositionScenario(
            String id,
            DatacenterDataInputMode dataInputMode,
            PowerInputGranularity powerInputGranularity,
            TemperatureInputGranularity temperatureInputGranularity,
            boolean roomAirModel,
            boolean thermalProtection,
            int expectedSystemCount,
            List<String> expectedStages,
            Duration tickDuration
    ) {
        this.id = id;
        this.dataInputMode = dataInputMode;
        this.powerInputGranularity = powerInputGranularity;
        this.temperatureInputGranularity = temperatureInputGranularity;
        this.roomAirModel = roomAirModel;
        this.thermalProtection = thermalProtection;
        this.expectedSystemCount = expectedSystemCount;
        this.expectedStages = List.copyOf(expectedStages);
        this.tickDuration = tickDuration;
    }

    /**
     * Returns every admitted combination of input mode, granularity, room-air model and protection.
     *
     * <p>The axes are covered without a cartesian product: granularity and protection alternate
     * across the room-air variants of each input mode. {@code TEMPERATURE_DRIVEN} appears only
     * without the coupled room, which is its only admitted shape.</p>
     */
    static List<CompositionScenario> admitted() {
        return List.of(
                new CompositionScenario("UTILIZATION-legacy-SERVER-unprotected",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, false, false, 6,
                        List.of("utilization", "power", "cooling", "temperature", "status", "energy")),
                new CompositionScenario("UTILIZATION-legacy-RACK-unprotected",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, false, false, 6,
                        List.of("utilization", "power", "cooling", "temperature", "status", "energy")),
                new CompositionScenario("UTILIZATION-legacy-SERVER-protected",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, false, true, 7,
                        List.of("protection", "utilization", "power", "cooling", "temperature", "status", "energy")),
                new CompositionScenario("UTILIZATION-coupled-SERVER-unprotected",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, true, false, 5,
                        List.of("utilization", "power", "temperature+cooling", "status", "energy")),
                new CompositionScenario("UTILIZATION-coupled-RACK-protected",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, true, true, 6,
                        List.of("protection", "utilization", "power", "temperature+cooling", "status", "energy")),
                new CompositionScenario("POWER-legacy-SERVER-unprotected",
                        DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, false, false, 5,
                        List.of("utilization+power", "cooling", "temperature", "status", "energy")),
                new CompositionScenario("POWER-legacy-RACK-protected",
                        DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, false, true, 6,
                        List.of("protection", "utilization+power", "cooling", "temperature", "status", "energy")),
                new CompositionScenario("POWER-coupled-SERVER-unprotected",
                        DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, true, false, 4,
                        List.of("utilization+power", "temperature+cooling", "status", "energy")),
                new CompositionScenario("POWER-coupled-RACK-protected",
                        DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                        TemperatureInputGranularity.RACK, true, true, 5,
                        List.of("protection", "utilization+power", "temperature+cooling", "status", "energy")),
                new CompositionScenario("TEMPERATURE-legacy-RACK-protected",
                        DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, false, true, 4,
                        List.of("utilization+power+temperature", "cooling", "status", "energy")),
                new CompositionScenario("TEMPERATURE-legacy-AISLE-unprotected",
                        DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.AISLE, false, false, 4,
                        List.of("utilization+power+temperature", "cooling", "status", "energy")));
    }

    /** Returns the admitted scenario with the given identifier. */
    static CompositionScenario named(String id) {
        return admitted().stream().filter(scenario -> scenario.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + id));
    }

    /** Returns a copy of this scenario using another power-input granularity. */
    CompositionScenario withPowerInputGranularity(PowerInputGranularity granularity) {
        return new CompositionScenario(id + "-" + granularity, dataInputMode, granularity,
                temperatureInputGranularity, roomAirModel, thermalProtection, expectedSystemCount, expectedStages,
                tickDuration);
    }

    /**
     * Returns a copy of this scenario whose engine advances in steps of another duration.
     *
     * <p>Only the clock changes: the same configuration, sources and seed are used, so a shorter
     * step exercises the same stages over a different simulated duration.</p>
     */
    CompositionScenario withTickDuration(Duration duration) {
        return new CompositionScenario(id + "-" + duration.toSeconds() + "s", dataInputMode, powerInputGranularity,
                temperatureInputGranularity, roomAirModel, thermalProtection, expectedSystemCount, expectedStages,
                duration);
    }

    /** Returns the step this scenario's engine advances by. */
    Duration tickDuration() {
        return tickDuration;
    }

    String id() {
        return id;
    }

    DatacenterDataInputMode dataInputMode() {
        return dataInputMode;
    }

    boolean roomAirModel() {
        return roomAirModel;
    }

    boolean thermalProtection() {
        return thermalProtection;
    }

    int expectedSystemCount() {
        return expectedSystemCount;
    }

    List<String> expectedStages() {
        return expectedStages;
    }

    /** Writes this scenario's datacenter file under the given directory and loads it. */
    DatacenterDefinition definition(Path directory) throws IOException {
        return new JsonDatacenterConfigLoader().load(file(directory));
    }

    /** Writes this scenario's datacenter file under the given directory. */
    Path file(Path directory) throws IOException {
        return write(directory, id, root -> {
            root.put("dataInputMode", dataInputMode.name());
            root.put("powerInputGranularity", powerInputGranularity.name());
            root.put("temperatureInputGranularity", temperatureInputGranularity.name());
            if (!thermalProtection)
                root.path("serverModels").forEach(model -> ((ObjectNode) model).remove("thermalProtection"));
            if (!roomAirModel) {
                root.remove("roomAirTemperature");
                // Dedicated rack cooling is only defined for the coupled room pipeline.
                root.remove("rackCooling");
            }
        });
    }

    /** Derives a datacenter definition from the checked-in test configuration. */
    static DatacenterDefinition load(Path directory, String name, Consumer<ObjectNode> customization)
            throws IOException {
        return new JsonDatacenterConfigLoader().load(write(directory, name, customization));
    }

    /** Writes a datacenter file derived from the checked-in test configuration. */
    static Path write(Path directory, String name, Consumer<ObjectNode> customization) throws IOException {
        ObjectNode root = (ObjectNode) JsonMapper.builder().build().readTree(Files.readString(BASE));
        customization.accept(root);
        Path file = directory.resolve(name + ".json");
        Files.writeString(file, root.toString());
        return file;
    }

    /** Assembles the composition under test with a probing engine. */
    Harness harness(Path directory) throws IOException {
        return harness(definition(directory));
    }

    /** Assembles the composition under test for an already loaded definition. */
    Harness harness(DatacenterDefinition definition) {
        Datacenter datacenter = new DatacenterFactory().create(definition);
        CompositionStageProbe engine = new CompositionStageProbe(new SimulationClock(tickDuration), datacenter);
        DatacenterSimulationComposition composition = new DatacenterSimulationCompositionFactory()
                .register(engine, definition, datacenter, workloadSource(definition),
                        powerInputSource(definition, datacenter), SILENT_HEALTH);
        engine.observeTemperatures(composition.temperatureSystem());
        engine.observeCoolingCapture(composition::coolingSnapshot);
        engine.observeAccumulatedEnergy(composition.energySystem()::getConsumedEnergyWh);
        return new Harness(this, definition, datacenter, engine, composition,
                recorder(definition, datacenter, composition));
    }

    /** Builds the history recorder an interactive consumer attaches after the composition. */
    static DatacenterSimulationHistoryRecorder recorder(
            DatacenterDefinition definition, Datacenter datacenter, DatacenterSimulationComposition composition) {
        return new DatacenterSimulationHistoryRecorder(
                new EnergyConsumptionSnapshotProvider(datacenter, composition.energySystem()),
                new TemperatureSnapshotProvider(datacenter, composition.temperatureSystem(),
                        composition.temperatureSystemOptions()),
                new HealthSnapshotProvider(datacenter, composition.healthSystem(), composition.temperatureSystem()),
                new DatacenterOperationalSnapshotProvider(datacenter, serverGroups(definition, datacenter)),
                composition::coolingSnapshot, new DatacenterSimulationHistory(), Optional.empty(),
                composition::coupledThermalSnapshot);
    }

    /** Returns the deterministic workload source the mode requires, or {@code null}. */
    static WorkloadSource workloadSource(DatacenterDefinition definition) {
        if (definition.dataInputMode() != DatacenterDataInputMode.UTILIZATION_DRIVEN) return null;
        return new ScaledWorkloadSource(new NoiseWorkloadSource(noise(), 0.001, 0.2f, 0.9f),
                new WorkloadFactorProviderFactory().create(definition));
    }

    /** Returns the deterministic power source the mode requires, or {@code null}. */
    static ServerPowerInputSource powerInputSource(DatacenterDefinition definition, Datacenter datacenter) {
        if (definition.dataInputMode() != DatacenterDataInputMode.POWER_DRIVEN) return null;
        return new PowerInputSourceFactory().create(definition, datacenter, noise(), 0.001, 0.20, 0.85);
    }

    private static FractalNoise noise() {
        return new FractalNoise(new PerlinNoise(NOISE_SEED), 5, 1.0f, 2.0f, 0.5f);
    }

    private static List<ServerGroupDefinition> serverGroups(DatacenterDefinition definition, Datacenter datacenter) {
        var aisles = definition.layout().hotAisles();
        if (aisles == null) return List.of();
        return aisles.stream().map(aisle -> new ServerGroupDefinition(aisle.code(),
                datacenter.getServers().stream().map(Server::getLocation)
                        .filter(location -> aisle.columns().contains(location.column()))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()))).toList();
    }

    /** Returns the simulation tick duration both interactive modes configure. */
    static Duration defaultTickDuration() {
        return Duration.ofMinutes(1);
    }

    @Override
    public String toString() {
        return id;
    }
}

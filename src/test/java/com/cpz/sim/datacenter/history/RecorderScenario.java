package com.cpz.sim.datacenter.history;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.factory.DatacenterFactory;
import com.cpz.sim.datacenter.factory.DatacenterSimulationComposition;
import com.cpz.sim.datacenter.factory.DatacenterSimulationCompositionFactory;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerGroupDefinition;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.system.EnergyConsumptionSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.workload.ConstantWorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * One deterministic room whose completed ticks can be captured by a history recorder.
 *
 * <p>Every variant derives from {@code src/test/resources/datacenter/composition-datacenter.json}
 * and drives the tick with a constant workload, so the same number of steps always produces the
 * same state: no noise source, no wall clock and no random seed participate. The coupled variant
 * keeps the room-air block and the dedicated rack unit of that file; the uncoupled variant removes
 * both, which is the only admitted way of running the legacy thermal route.</p>
 *
 * <p>The scenario owns the model, the engine and the composition, and exposes the four snapshot
 * providers and the two captures a recorder consumes. It records nothing by itself: building it and
 * stepping it never touches a history.</p>
 *
 * @author CPZ
 */
final class RecorderScenario {

    /** Utilization every server reports on every tick, so a step depends only on the step count. */
    static final double CONSTANT_UTILIZATION = 0.5;

    /** Simulated duration of one step. */
    static final Duration TICK_DURATION = Duration.ofMinutes(1);

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    private final DatacenterDefinition definition;
    private final Datacenter datacenter;
    private final SimulationEngine engine;
    private final DatacenterSimulationComposition composition;

    private RecorderScenario(DatacenterDefinition definition) {
        this.definition = definition;
        this.datacenter = new DatacenterFactory().create(definition);
        this.engine = new SimulationEngine(new SimulationClock(TICK_DURATION));
        this.composition = new DatacenterSimulationCompositionFactory().register(engine, definition, datacenter,
                new ConstantWorkloadSource(CONSTANT_UTILIZATION), null);
    }

    /** Builds the coupled room-air variant, which publishes both cooling and thermal captures. */
    static RecorderScenario coupled(Path directory) throws IOException {
        return new RecorderScenario(load(directory, "coupled", root -> { }));
    }

    /** Builds the legacy variant without room air, whose coupled thermal capture stays empty. */
    static RecorderScenario uncoupled(Path directory) throws IOException {
        return new RecorderScenario(load(directory, "uncoupled", root -> {
            root.remove("roomAirTemperature");
            root.remove("rackCooling");
        }));
    }

    private static DatacenterDefinition load(Path directory, String name, Consumer<ObjectNode> customization)
            throws IOException {
        ObjectNode root = (ObjectNode) JsonMapper.builder().build().readTree(Files.readString(BASE));
        customization.accept(root);
        Path file = directory.resolve(name + ".json");
        Files.writeString(file, root.toString());
        return new JsonDatacenterConfigLoader().load(file);
    }

    DatacenterDefinition definition() {
        return definition;
    }

    Datacenter datacenter() {
        return datacenter;
    }

    DatacenterSimulationComposition composition() {
        return composition;
    }

    TemperatureSystem temperatureSystem() {
        return composition.temperatureSystem();
    }

    /** Advances the room exactly one tick without capturing anything. */
    SimulationTick step() {
        return engine.step();
    }

    /** Returns the current tick without advancing anything. */
    SimulationTick currentTick() {
        return engine.currentTick();
    }

    EnergyConsumptionSnapshotProvider energyProvider() {
        return new EnergyConsumptionSnapshotProvider(datacenter, composition.energySystem());
    }

    /** Returns an energy provider that reads the accumulated energy through {@code probe}. */
    EnergyConsumptionSnapshotProvider energyProvider(EnergyConsumptionSystem probe) {
        return new EnergyConsumptionSnapshotProvider(datacenter, probe);
    }

    TemperatureSnapshotProvider temperatureProvider() {
        return new TemperatureSnapshotProvider(datacenter, composition.temperatureSystem(),
                composition.temperatureSystemOptions());
    }

    HealthSnapshotProvider healthProvider() {
        return new HealthSnapshotProvider(datacenter, composition.healthSystem(), composition.temperatureSystem());
    }

    DatacenterOperationalSnapshotProvider operationalProvider() {
        return new DatacenterOperationalSnapshotProvider(datacenter, serverGroups());
    }

    Supplier<Optional<CoolingSnapshot>> coolingSupplier() {
        return composition::coolingSnapshot;
    }

    Supplier<Optional<CoupledRoomThermalSnapshot>> coupledThermalSupplier() {
        return composition::coupledThermalSnapshot;
    }

    /** Builds the recorder an interactive consumer attaches, with both captures and no hot aisles. */
    DatacenterSimulationHistoryRecorder recorder() {
        return recorder(new DatacenterSimulationHistory(), Optional.empty());
    }

    /** Builds the recorder with both captures over the given destination histories. */
    DatacenterSimulationHistoryRecorder recorder(
            DatacenterSimulationHistory history,
            Optional<HotAisleTemperatureHistoryRecorder> hotAisleRecorder
    ) {
        return new DatacenterSimulationHistoryRecorder(energyProvider(), temperatureProvider(), healthProvider(),
                operationalProvider(), coolingSupplier(), history, hotAisleRecorder, coupledThermalSupplier());
    }

    /** Resolves a rack to the hot aisle its column belongs to, as the layout declares them. */
    Function<RackLocation, String> hotAisleCodeResolver() {
        Map<String, String> aisleByColumn = new LinkedHashMap<>();
        definition.layout().hotAisles().forEach(aisle ->
                aisle.columns().forEach(column -> aisleByColumn.put(column, aisle.code())));
        return location -> aisleByColumn.get(location.column());
    }

    /** Returns the hot-aisle codes in declaration order. */
    List<String> hotAisleCodes() {
        return definition.layout().hotAisles().stream().map(aisle -> aisle.code()).toList();
    }

    /** Returns every installed server location, in model order. */
    List<Server> servers() {
        return datacenter.getServers();
    }

    /** Overwrites the stored temperature of every server without touching any input stage. */
    void setEveryServerTemperature(double celsius) {
        datacenter.getServers().forEach(server ->
                composition.temperatureSystem().setTemperatureCelsiusAt(server.getLocation(), celsius));
    }

    /** Returns the server groups a consumer derives from the declared hot aisles. */
    List<ServerGroupDefinition> serverGroups() {
        var aisles = definition.layout().hotAisles();
        if (aisles == null) return List.of();
        return aisles.stream().map(aisle -> new ServerGroupDefinition(aisle.code(),
                datacenter.getServers().stream().map(Server::getLocation)
                        .filter(location -> aisle.columns().contains(location.column()))
                        .collect(Collectors.toUnmodifiableSet()))).toList();
    }
}

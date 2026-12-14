package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.cooling.CoolingConfiguration;
import com.cpz.sim.datacenter.cooling.CoolingSnapshotCoordinator;
import com.cpz.sim.datacenter.cooling.DatacenterCoolingTickInputProvider;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.system.CoolingSystem;
import com.cpz.sim.datacenter.system.CoupledRoomTemperatureSystem;
import com.cpz.sim.datacenter.system.EnergyConsumptionSystem;
import com.cpz.sim.datacenter.system.RackCoolingSystem;
import com.cpz.sim.datacenter.system.ServerHealthSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.temperature.CoolingSnapshotTemperatureReferenceProvider;
import com.cpz.sim.datacenter.temperature.SimpleServerTemperatureModel;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.Simulatable;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Complete tick composition of an interactive datacenter simulation.
 *
 * <p>One instance owns every system of a simulation tick, from thermal protection and
 * authoritative input through to health and energy, and exposes the effective instances that
 * operator controls and snapshot providers need. The consumer keeps owning the runtime model, the
 * engine and its clock, the input sources and the health options. This composition creates no
 * engine, thread, timer or history, and reads no configuration file or system property.</p>
 *
 * <h2>Tick order</h2>
 * <ol>
 *   <li>thermal protection, when the configuration enables it and the input mode admits it;</li>
 *   <li>authoritative input: workload followed by power consumption, the configured server or rack
 *       power source, or the observed rack temperature;</li>
 *   <li>zone cooling coordination, only on the uncoupled route, which publishes the capture that
 *       the thermal reference provider reads;</li>
 *   <li>the thermal update, owned by the temperature system or, when the room-air model is
 *       configured, by the coupled room system that also captures its own cooling;</li>
 *   <li>health, then energy.</li>
 * </ol>
 *
 * <p>Exactly one registered stage writes server temperatures per tick: the thermal update on the
 * power-derived routes, and the observed-telemetry input on {@code TEMPERATURE_DRIVEN}, which is
 * never followed by a second power-based write. Exactly one stage captures cooling: the
 * coordination stage on the uncoupled route and the coupled room system otherwise. The order and
 * the selection are those of {@link DatacenterInputPipelineFactory}, which remains the single
 * implementation of both.</p>
 *
 * <h2>Lifecycle</h2>
 * <p>{@link DatacenterSimulationCompositionFactory} builds every system and resolves every
 * incompatibility before registering the first one, so a rejected configuration leaves the
 * caller's engine untouched. Registration happens once, in the order above, and never advances the
 * clock: the first {@link SimulationEngine#step()} is the consumer's decision. Capturing history
 * and snapshots after each step also remains the consumer's responsibility.</p>
 *
 * <p>Before the first step {@link #coolingSnapshot()} and {@link #coupledThermalSnapshot()} are
 * empty; no initial capture is invented. {@link SimulationEngine#reset()} visits the registered
 * systems in registration order, returns both captures to that initial emptiness and restores the
 * cooling controls, so replaying the same inputs reproduces the first tick.</p>
 *
 * <h2>Preconditions</h2>
 * <p>The definition must declare a cooling block, because the interactive routes resolve inlet-air
 * temperature per cooling zone. {@code UTILIZATION_DRIVEN} requires a workload source and
 * {@code POWER_DRIVEN} a server power source; a mode never requires the source of another mode.
 * {@code TEMPERATURE_DRIVEN} is rejected together with the room-air model, as the coupled factory
 * already rejects it.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * SimulationEngine engine = new SimulationEngine(new SimulationClock(Duration.ofMinutes(1)));
 * DatacenterSimulationComposition composition = new DatacenterSimulationCompositionFactory()
 *         .register(engine, definition, datacenter, workloadSource, null, healthOptions);
 * SimulationTick tick = engine.step();
 * composition.coolingSnapshot().ifPresent(view::show);
 * }</pre>
 *
 * @author CPZ
 */
public final class DatacenterSimulationComposition {

    /**
     * Zone cooling coordination as one registered stage of the uncoupled route.
     *
     * <p>Keeps the capture it installs in the temperature reference provider, so the consumer
     * reads the same instance the thermal update consumed and no parallel state is kept.</p>
     */
    static final class CoolingCoordinationStage implements Simulatable {

        private final CoolingSnapshotCoordinator coordinator;
        private final CoolingSystem coolingSystem;
        private CoolingSnapshot lastSnapshot;

        CoolingCoordinationStage(CoolingSnapshotCoordinator coordinator, CoolingSystem coolingSystem) {
            this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
            this.coolingSystem = Objects.requireNonNull(coolingSystem, "coolingSystem must not be null");
        }

        @Override
        public void update(SimulationTick tick) {
            lastSnapshot = coordinator.update(tick);
        }

        @Override
        public void reset() {
            coolingSystem.reset();
            lastSnapshot = null;
        }

        Optional<CoolingSnapshot> lastSnapshot() {
            return Optional.ofNullable(lastSnapshot);
        }
    }

    private final TemperatureSystemOptions temperatureSystemOptions;
    private final CoolingSystem coolingSystem;
    private final TemperatureSystem temperatureSystem;
    private final Optional<CoupledRoomTemperatureSystem> coupledRoomSystem;
    private final CoolingCoordinationStage coolingCoordination;
    private final ServerHealthSystem healthSystem;
    private final EnergyConsumptionSystem energySystem;
    private final List<Simulatable> systems;

    /**
     * Assembles every system of the tick without touching any engine.
     *
     * @param inputPipelineFactory shared selection and ordering of protection, input and thermal update
     * @param definition validated datacenter definition, including its cooling block
     * @param datacenter runtime model the caller owns
     * @param workloadSource authoritative workload, required by {@code UTILIZATION_DRIVEN}
     * @param serverPowerInputSource authoritative power, required by {@code POWER_DRIVEN}
     * @param healthOptions thresholds the consumer resolved for the health stage
     *
     * @throws NullPointerException if a required argument is {@code null}
     * @throws IllegalArgumentException if the configuration is inconsistent or declares no cooling
     */
    DatacenterSimulationComposition(
            DatacenterInputPipelineFactory inputPipelineFactory,
            DatacenterDefinition definition,
            Datacenter datacenter,
            WorkloadSource workloadSource,
            ServerPowerInputSource serverPowerInputSource,
            ServerHealthOptions healthOptions
    ) {
        Objects.requireNonNull(inputPipelineFactory, "inputPipelineFactory must not be null");
        Objects.requireNonNull(datacenter, "datacenter must not be null");
        Objects.requireNonNull(healthOptions, "healthOptions must not be null");
        temperatureSystemOptions = new TemperatureSystemOptionsFactory().create(definition);
        CoolingConfiguration coolingConfiguration = new CoolingConfigurationFactory()
                .create(definition, datacenter)
                .orElseThrow(() -> new IllegalArgumentException(
                        "the interactive composition requires a cooling configuration"));
        coolingSystem = new CoolingSystem(coolingConfiguration);
        CoolingSnapshotTemperatureReferenceProvider reference =
                new CoolingSnapshotTemperatureReferenceProvider(coolingConfiguration);
        temperatureSystem = new TemperatureSystem(datacenter, temperatureSystemOptions,
                new SimpleServerTemperatureModel(), reference);
        coupledRoomSystem = new CoupledRoomTemperatureSystemFactory()
                .create(definition, datacenter, temperatureSystem, Optional.of(coolingSystem));
        coolingCoordination = coupledRoomSystem.isPresent() ? null : new CoolingCoordinationStage(
                new CoolingSnapshotCoordinator(new DatacenterCoolingTickInputProvider(datacenter),
                        coolingSystem, reference),
                coolingSystem);
        healthSystem = new ServerHealthSystem(datacenter, temperatureSystem, healthOptions);
        energySystem = new EnergyConsumptionSystem(datacenter);
        List<Simulatable> ordered = new ArrayList<>(inputPipelineFactory.createInputSystems(definition, datacenter,
                temperatureSystem, temperatureSystemOptions, workloadSource, serverPowerInputSource,
                coupledRoomSystem.orElse(null), coolingCoordination));
        ordered.add(healthSystem);
        ordered.add(energySystem);
        systems = List.copyOf(ordered);
    }

    /** Registers every assembled system on the caller's engine, in tick order. */
    void registerOn(SimulationEngine engine) {
        for (Simulatable system : systems) engine.register(system);
    }

    /** Returns the per-server thermal state store read by snapshots, health and controls. */
    public TemperatureSystem temperatureSystem() {
        return temperatureSystem;
    }

    /** Returns the thermal options used to build the composition, for snapshot providers. */
    public TemperatureSystemOptions temperatureSystemOptions() {
        return temperatureSystemOptions;
    }

    /** Returns the room cooling controls the thermal route actually consumes. */
    public CoolingSystem coolingSystem() {
        return coolingSystem;
    }

    /** Returns the dedicated rack cooling controls, present only with the coupled room model. */
    public Optional<RackCoolingSystem> rackCoolingSystem() {
        return coupledRoomSystem.flatMap(CoupledRoomTemperatureSystem::rackCoolingSystem);
    }

    /** Returns the health system registered in the tick. */
    public ServerHealthSystem healthSystem() {
        return healthSystem;
    }

    /** Returns the energy ledger registered as the last stage of the tick. */
    public EnergyConsumptionSystem energySystem() {
        return energySystem;
    }

    /** Returns the coupled room thermal owner, present only when the room-air model is configured. */
    public Optional<CoupledRoomTemperatureSystem> coupledRoomSystem() {
        return coupledRoomSystem;
    }

    /**
     * Returns the latest cooling capture of the tick.
     *
     * @return the capture published by the single cooling stage, or empty before the first step
     *         and after a reset
     */
    public Optional<CoolingSnapshot> coolingSnapshot() {
        return coupledRoomSystem.isPresent()
                ? coupledRoomSystem.orElseThrow().lastCoolingSnapshot()
                : coolingCoordination.lastSnapshot();
    }

    /**
     * Returns the latest coupled room thermal capture.
     *
     * @return the capture of the coupled owner, or empty on the uncoupled route, before the first
     *         step and after a reset
     */
    public Optional<CoupledRoomThermalSnapshot> coupledThermalSnapshot() {
        return coupledRoomSystem.flatMap(CoupledRoomTemperatureSystem::lastSnapshot);
    }
}

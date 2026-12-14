package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;

import java.util.Objects;

/**
 * Registers the complete tick of an interactive simulation on the caller's engine.
 *
 * <p>This is the single entry point consumers need to stop assembling the tick themselves: it
 * selects thermal protection and authoritative input through {@link DatacenterInputPipelineFactory},
 * interleaves zone cooling coordination where the uncoupled route requires it, installs the
 * matching thermal owner and closes the tick with health and energy.</p>
 *
 * <p>Every system is created and every incompatibility is resolved before the first registration,
 * so a configuration this factory rejects never leaves a partially composed engine behind.
 * Registration does not advance the clock.</p>
 *
 * @author CPZ
 * @see DatacenterSimulationComposition
 */
public final class DatacenterSimulationCompositionFactory {

    private final DatacenterInputPipelineFactory inputPipelineFactory;
    private final ServerHealthOptionsFactory healthOptionsFactory;

    public DatacenterSimulationCompositionFactory() {
        this(new DatacenterInputPipelineFactory(), new ServerHealthOptionsFactory());
    }

    public DatacenterSimulationCompositionFactory(
            DatacenterInputPipelineFactory inputPipelineFactory,
            ServerHealthOptionsFactory healthOptionsFactory
    ) {
        this.inputPipelineFactory =
                Objects.requireNonNull(inputPipelineFactory, "inputPipelineFactory must not be null");
        this.healthOptionsFactory =
                Objects.requireNonNull(healthOptionsFactory, "healthOptionsFactory must not be null");
    }

    /**
     * Registers the tick using the health thresholds declared by the definition.
     *
     * @param engine engine owned by the caller
     * @param definition validated datacenter definition, including its cooling block
     * @param datacenter runtime model owned by the caller
     * @param workloadSource authoritative workload, required by {@code UTILIZATION_DRIVEN}
     * @param serverPowerInputSource authoritative power, required by {@code POWER_DRIVEN}
     * @return the composition exposing the effective systems and captures
     *
     * @throws NullPointerException if a required argument is {@code null}
     * @throws IllegalArgumentException if the configuration is inconsistent or declares no cooling
     */
    public DatacenterSimulationComposition register(
            SimulationEngine engine,
            DatacenterDefinition definition,
            Datacenter datacenter,
            WorkloadSource workloadSource,
            ServerPowerInputSource serverPowerInputSource
    ) {
        return register(engine, definition, datacenter, workloadSource, serverPowerInputSource,
                healthOptionsFactory.create(definition));
    }

    /**
     * Registers the tick using health thresholds the consumer resolved elsewhere.
     *
     * @param engine engine owned by the caller
     * @param definition validated datacenter definition, including its cooling block
     * @param datacenter runtime model owned by the caller
     * @param workloadSource authoritative workload, required by {@code UTILIZATION_DRIVEN}
     * @param serverPowerInputSource authoritative power, required by {@code POWER_DRIVEN}
     * @param healthOptions thresholds for the health stage
     * @return the composition exposing the effective systems and captures
     *
     * @throws NullPointerException if a required argument is {@code null}
     * @throws IllegalArgumentException if the configuration is inconsistent or declares no cooling
     */
    public DatacenterSimulationComposition register(
            SimulationEngine engine,
            DatacenterDefinition definition,
            Datacenter datacenter,
            WorkloadSource workloadSource,
            ServerPowerInputSource serverPowerInputSource,
            ServerHealthOptions healthOptions
    ) {
        Objects.requireNonNull(engine, "engine must not be null");
        DatacenterSimulationComposition composition = new DatacenterSimulationComposition(inputPipelineFactory,
                definition, datacenter, workloadSource, serverPowerInputSource, healthOptions);
        composition.registerOn(engine);
        return composition;
    }
}

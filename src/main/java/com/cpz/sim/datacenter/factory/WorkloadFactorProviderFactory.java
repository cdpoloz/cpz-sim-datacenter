package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinitionLocationResolver;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidator;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.workload.ServerLocationWorkloadFactorProvider;
import com.cpz.sim.datacenter.workload.ServerWorkloadFactorProvider;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Builds the per-server workload factor provider declared by a datacenter
 * configuration.
 *
 * <p>Factors are indexed by {@link ServerLocation}, not by the textual server
 * code, because two different installed positions can render the same code.
 *
 * @author CPZ
 */
public class WorkloadFactorProviderFactory {

    private final DatacenterConfigValidator validator;

    public WorkloadFactorProviderFactory() {
        this(new DatacenterConfigValidator());
    }

    public WorkloadFactorProviderFactory(DatacenterConfigValidator validator) {
        this.validator = Objects.requireNonNull(validator, "validator cannot be null");
    }

    /**
     * Validates the definition and indexes every declared {@code workloadFactor}
     * by the effective physical location of its server.
     *
     * <p>A definition that omits {@code column} is resolved through
     * {@link ServerDefinitionLocationResolver}, which requires the rack code to
     * be unambiguous.
     *
     * @param definition datacenter configuration to read
     * @return a provider that resolves each factor by {@code ServerLocation}
     */
    public ServerWorkloadFactorProvider create(DatacenterDefinition definition) {
        validator.validate(definition);
        Map<ServerLocation, Float> factorsByServerLocation = new HashMap<>();
        for (ServerDefinition server : definition.servers()) {
            ServerLocation location = ServerDefinitionLocationResolver.resolve(definition, server);
            factorsByServerLocation.put(location, server.workloadFactor());
        }
        return new ServerLocationWorkloadFactorProvider(factorsByServerLocation);
    }
}

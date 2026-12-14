package com.cpz.sim.datacenter.workload;

import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.Map;
import java.util.Objects;

/**
 * Supplies the per-server workload factor indexed by physical server location.
 *
 * <p>This is the unambiguous counterpart of
 * {@link MapServerWorkloadFactorProvider}. The textual server code produced by
 * {@link ServerLocation#code()} is a presentation value: two different installed
 * positions can render the same text, for example {@code (A, B-C, D)} and
 * {@code (A-B, C, D)}. Indexing by {@link ServerLocation} keeps one factor per
 * physical position.
 *
 * <p>Lookup is a constant-time map access on {@link Server#getLocation()}, so it
 * adds no per-tick scan. Equal locations resolve to the same factor, so a caller
 * may rebuild the location instead of holding the original instance.
 *
 * @author CPZ
 */
public final class ServerLocationWorkloadFactorProvider implements ServerWorkloadFactorProvider {

    private final Map<ServerLocation, Float> factorsByServerLocation;
    private final float defaultFactor;

    /**
     * Creates a provider that falls back to a factor of {@code 1.0} for servers
     * absent from the map.
     */
    public ServerLocationWorkloadFactorProvider(Map<ServerLocation, Float> factorsByServerLocation) {
        this(factorsByServerLocation, 1.0f);
    }

    /**
     * Creates a provider with an explicit fallback factor.
     *
     * @param factorsByServerLocation factors indexed by physical server location
     * @param defaultFactor factor applied to servers absent from the map
     * @throws IllegalArgumentException if any factor is not finite or is negative
     */
    public ServerLocationWorkloadFactorProvider(Map<ServerLocation, Float> factorsByServerLocation, float defaultFactor) {
        this.factorsByServerLocation = Map.copyOf(
                Objects.requireNonNull(factorsByServerLocation, "factorsByServerLocation cannot be null")
        );
        validateFactor(defaultFactor, "defaultFactor");
        for (Map.Entry<ServerLocation, Float> entry : this.factorsByServerLocation.entrySet())
            validateFactor(entry.getValue(), "factor for server location: " + entry.getKey());
        this.defaultFactor = defaultFactor;
    }

    private static void validateFactor(float factor, String name) {
        if (!Float.isFinite(factor) || factor < 0.0f)
            throw new IllegalArgumentException(name + " must be finite and non-negative");
    }

    @Override
    public float getFactor(Server server) {
        Objects.requireNonNull(server, "server cannot be null");
        return factorsByServerLocation.getOrDefault(server.getLocation(), defaultFactor);
    }
}

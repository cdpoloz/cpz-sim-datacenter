package com.cpz.sim.datacenter.workload;

import com.cpz.sim.datacenter.model.Server;

import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.Map;
import java.util.Objects;

/**
 * Supplies the per-server workload factor indexed by the textual server code.
 *
 * <p><strong>Limitation.</strong> {@link ServerLocation#code()} is a
 * presentation value, not an identity: two different installed positions can
 * render the same text, for example {@code (A, B-C, D)} and {@code (A-B, C, D)}.
 * Such servers share one entry of this map and therefore one factor, and the
 * caller that builds the map silently keeps a single value for both. This
 * behavior is preserved for existing clients that already hold factors keyed by
 * code.
 *
 * <p>Configuration-driven code builds factors with
 * {@link com.cpz.sim.datacenter.factory.WorkloadFactorProviderFactory}, which
 * uses {@link ServerLocationWorkloadFactorProvider} and is unambiguous. Prefer
 * that provider whenever the physical locations are known.
 *
 * @author CPZ
 */
public final class MapServerWorkloadFactorProvider implements ServerWorkloadFactorProvider {

    private final Map<String, Float> factorsByServerCode;
    private final float defaultFactor;

    public MapServerWorkloadFactorProvider(Map<String, Float> factorsByServerCode) {
        this(factorsByServerCode, 1.0f);
    }

    public MapServerWorkloadFactorProvider(Map<String, Float> factorsByServerCode, float defaultFactor) {
        this.factorsByServerCode = Map.copyOf(
                Objects.requireNonNull(factorsByServerCode, "factorsByServerCode cannot be null")
        );
        validateFactor(defaultFactor, "defaultFactor");
        for (Map.Entry<String, Float> entry : this.factorsByServerCode.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank())
                throw new IllegalArgumentException("server code cannot be null or blank");
            if (entry.getValue() == null)
                throw new IllegalArgumentException("factor cannot be null for server code: " + entry.getKey());
            validateFactor(entry.getValue(), "factor for server code: " + entry.getKey());
        }
        this.defaultFactor = defaultFactor;
    }

    private static void validateFactor(float factor, String name) {
        if (!Float.isFinite(factor) || factor < 0.0f)
            throw new IllegalArgumentException(name + " must be finite and non-negative");
    }

    @Override
    public float getFactor(Server server) {
        Objects.requireNonNull(server, "server cannot be null");
        return factorsByServerCode.getOrDefault(server.getCode(), defaultFactor);
    }
}

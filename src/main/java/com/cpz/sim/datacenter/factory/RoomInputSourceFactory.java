package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.workload.NoiseWorkloadSource;
import com.cpz.sim.datacenter.workload.ScaledWorkloadSource;
import com.cpz.utils.noise.FractalNoise;
import com.cpz.utils.noise.PerlinNoise;

import java.util.Objects;

/**
 * Builds the authoritative input sources of one room, reproducibly and in isolation.
 *
 * <p>The sources are the ones the traditional single-room paths build, with the same parameters, so a
 * room given the seed a traditional run uses produces the same series. The only difference is where the
 * seed comes from: {@link RoomSeedPolicy} resolves it per room instead of fixing one for the process.
 *
 * <p>Every call builds new objects, including a new {@link FractalNoise} over a new {@link PerlinNoise},
 * so two rooms never share a generator. Noise is a pure function of its seed and of the queried
 * coordinate, so sharing one would not corrupt state, but it would make two rooms consume the same
 * series by accident; a seed per room keeps that explicit. This factory holds no mutable state.
 *
 * <h2>Recorded inputs</h2>
 * <p>A room whose run replays a workbook takes its authoritative input from
 * {@link #create(RoomScopedDatacenterDefinition, RoomDatasetImport, SiteDatasetPlan)} instead. That
 * source is a lookup in an immutable series, so no seed, no generator and none of the parameters
 * below take any part in it: a recorded fraction reaches the model exactly as it was recorded, with
 * no workload factor, no noise and no role multiplier applied on top. The two paths never mix
 * inside one room, and which one a room takes is decided by its plan and by nothing else - never
 * by whether a file happens to be there.
 *
 * <h2>Per mode</h2>
 * <ul>
 *   <li>{@code UTILIZATION_DRIVEN}: a {@link NoiseWorkloadSource} wrapped once in a
 *       {@link ScaledWorkloadSource} with the per-server factors of the definition; no power source.</li>
 *   <li>{@code POWER_DRIVEN}: the source {@link PowerInputSourceFactory} selects, which honours the
 *       {@code SERVER} and {@code RACK} granularities, the rack-to-server split and the per-instance
 *       cache; no workload source.</li>
 *   <li>{@code TEMPERATURE_DRIVEN}: neither. The observed rack or hot-aisle telemetry is resolved from
 *       the definition inside the composition, keeping the configured hot aisles.
 *       <b>The seed does not reach it:</b> the temperature sources are deterministic functions of the
 *       rack or aisle identifier and of the tick index, so changing the seed leaves their traces
 *       unchanged, and two rooms that repeat an identifier observe the same series. Their algorithm is
 *       not altered here.</li>
 * </ul>
 *
 * @author CPZ
 */
final class RoomInputSourceFactory {

    /** Noise octaves, frequency, lacunarity and persistence of the traditional single-room paths. */
    private static final int OCTAVES = 5;
    private static final float FREQUENCY = 1.0f;
    private static final float LACUNARITY = 2.0f;
    private static final float PERSISTENCE = 0.5f;

    /** Workload parameters of the traditional single-room paths. */
    private static final double WORKLOAD_SPEED = 0.001;
    private static final float MIN_UTILIZATION = 0.2f;
    private static final float MAX_UTILIZATION = 0.9f;

    /** Power parameters of the traditional single-room paths. */
    private static final double POWER_SPEED = 0.001;
    private static final double MIN_DYNAMIC_POWER_RATIO = 0.20;
    private static final double MAX_DYNAMIC_POWER_RATIO = 0.85;

    /**
     * Builds the sources of a room using the seed the policy resolves for it.
     *
     * @param room validated room, which supplies both the identity and the definition
     * @param datacenter model built from {@code room.definition()}
     * @param seedPolicy policy that resolves the seed of this room
     * @return the sources the configured mode requires
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    RoomInputSources create(RoomScopedDatacenterDefinition room, Datacenter datacenter, RoomSeedPolicy seedPolicy) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        return create(room, datacenter, seedPolicy.seedFor(room.roomCode()));
    }

    /**
     * Builds the sources of a room using an already resolved seed.
     *
     * @param room validated room, which supplies the definition
     * @param datacenter model built from {@code room.definition()}
     * @param seed effective seed of this room; any {@code long} is valid
     * @return the sources the configured mode requires
     *
     * @throws NullPointerException if {@code room} or {@code datacenter} is {@code null}
     */
    RoomInputSources create(RoomScopedDatacenterDefinition room, Datacenter datacenter, long seed) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(datacenter, "datacenter cannot be null");
        DatacenterDefinition definition = room.definition();
        return switch (definition.dataInputMode()) {
            case UTILIZATION_DRIVEN -> new RoomInputSources(
                    new ScaledWorkloadSource(
                            new NoiseWorkloadSource(noise(seed), WORKLOAD_SPEED, MIN_UTILIZATION, MAX_UTILIZATION),
                            new WorkloadFactorProviderFactory().create(definition)),
                    null);
            case POWER_DRIVEN -> new RoomInputSources(
                    null,
                    new PowerInputSourceFactory().create(definition, datacenter, noise(seed), POWER_SPEED,
                            MIN_DYNAMIC_POWER_RATIO, MAX_DYNAMIC_POWER_RATIO));
            case TEMPERATURE_DRIVEN -> new RoomInputSources(null, null);
        };
    }

    /**
     * Builds the recorded source of a room whose run replays a workbook.
     *
     * <p>No seed is involved and nothing is generated: the effective mode decides which of the two
     * interfaces is wired in, and the other stays {@code null}, exactly as it does for a generated
     * room. {@code TEMPERATURE_DRIVEN} cannot reach here, because
     * {@link ReplayRoomSource} refuses it when the run is written.
     *
     * @param room validated room, which supplies the effective definition
     * @param imported the verified observations of that room
     * @param plan the run whose grid decides which instant each tick asks for
     * @return the single source the effective mode requires
     *
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if the effective mode is {@code TEMPERATURE_DRIVEN}, which
     *         no server replay can drive
     */
    RoomInputSources create(RoomScopedDatacenterDefinition room, RoomDatasetImport imported,
            SiteDatasetPlan plan) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(imported, "imported cannot be null");
        Objects.requireNonNull(plan, "plan cannot be null");
        ReplayRoomInputSource source = new ReplayRoomInputSource(imported, plan);
        return switch (room.definition().dataInputMode()) {
            case UTILIZATION_DRIVEN -> new RoomInputSources(source, null);
            case POWER_DRIVEN -> new RoomInputSources(null, source);
            case TEMPERATURE_DRIVEN -> throw new IllegalArgumentException("room '"
                    + room.roomCode().value() + "' replays ServerSamples, which cannot drive"
                    + " TEMPERATURE_DRIVEN");
        };
    }

    /** Returns a new fractal noise over a new Perlin generator seeded with {@code seed}. */
    private static FractalNoise noise(long seed) {
        return new FractalNoise(new PerlinNoise(seed), OCTAVES, FREQUENCY, LACUNARITY, PERSISTENCE);
    }
}

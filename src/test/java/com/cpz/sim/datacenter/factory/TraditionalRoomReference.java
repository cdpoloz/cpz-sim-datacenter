package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.Objects;

/**
 * The single-room path a traditional consumer already had, assembled by hand for MS05g.
 *
 * <p>Its own model, its own engine and clock, its own composition, its own input sources and its own
 * {@link DatacenterSimulationHistoryRecorder}: nothing here is borrowed from a site. It deliberately
 * does <b>not</b> use {@link DatacenterSiteCoordinator}, {@link RoomSimulationSession} or
 * {@link DatacenterSiteSessionFactory}, because those are what MS05g is checking; an expectation
 * produced by the thing under test would prove nothing.
 *
 * <p>What it does share with a session is production code that composes a tick and captures it —
 * {@code DatacenterSimulationCompositionFactory} and the four snapshot providers. That is by design
 * and is the stated limit of this comparison: MS05g shows that a site <em>drives</em> that shared
 * machinery exactly as a traditional consumer does, not that the machinery itself is correct, which
 * is what the F05/F06/F07 suites cover.
 *
 * <p>The seed is handed over as a {@code long}, never as a {@link RoomSeedPolicy}: resolving it with
 * the same object the site uses would hide a confusion between a site's global seed and a room's
 * effective one.
 *
 * @author CPZ
 */
final class TraditionalRoomReference {

    private final DatacenterDefinition definition;
    private final Datacenter datacenter;
    private final SimulationEngine engine;
    private final DatacenterSimulationComposition composition;
    private final RoomInputSources sources;
    private final DatacenterSimulationHistoryRecorder recorder;
    private final long seed;

    private TraditionalRoomReference(DatacenterDefinition definition, Datacenter datacenter,
            SimulationEngine engine, DatacenterSimulationComposition composition, RoomInputSources sources,
            DatacenterSimulationHistoryRecorder recorder, long seed) {
        this.definition = definition;
        this.datacenter = datacenter;
        this.engine = engine;
        this.composition = composition;
        this.sources = sources;
        this.recorder = recorder;
        this.seed = seed;
    }

    /**
     * Assembles the traditional path for one room, at the origin of its logical time.
     *
     * <p>Nothing is advanced, no sample is read and no history is recorded until {@link #step()} is
     * called, which mirrors how a coordinator leaves a freshly built site.
     *
     * @param room the room, scoped so the input-source factory can read its definition
     * @param step simulated duration of one tick
     * @param seed effective seed of this room, used literally
     * @return a reference standing at tick {@code 0}
     */
    static TraditionalRoomReference of(RoomScopedDatacenterDefinition room, Duration step, long seed) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        DatacenterDefinition definition = room.definition();
        Datacenter datacenter = new DatacenterFactory().create(definition);
        RoomInputSources sources = new RoomInputSourceFactory().create(room, datacenter, seed);
        SimulationEngine engine = new SimulationEngine(new SimulationClock(step));
        DatacenterSimulationComposition composition = new DatacenterSimulationCompositionFactory()
                .register(engine, definition, datacenter, sources.workloadSource(),
                        sources.serverPowerInputSource());
        return new TraditionalRoomReference(definition, datacenter, engine, composition, sources,
                CompositionScenario.recorder(definition, datacenter, composition), seed);
    }

    /**
     * Advances this reference one tick and records it, which is one step of a traditional consumer.
     *
     * @return the snapshot the recorder stored for the tick just produced
     */
    DatacenterSimulationStepSnapshot step() {
        return recorder.record(engine.step());
    }

    /** Returns the tick this reference stands on. */
    SimulationTick currentTick() {
        return engine.currentTick();
    }

    /** Returns the history the recorder has accumulated, one entry per recorded tick. */
    DatacenterSimulationHistory history() {
        return recorder.history();
    }

    /** Returns the definition this reference was built from. */
    DatacenterDefinition definition() {
        return definition;
    }

    /** Returns this reference's own model, which no other object may reach. */
    Datacenter datacenter() {
        return datacenter;
    }

    /** Returns this reference's own composition. */
    DatacenterSimulationComposition composition() {
        return composition;
    }

    /** Returns this reference's own input sources, exactly one of which the mode requires. */
    RoomInputSources sources() {
        return sources;
    }

    /** Returns the effective seed this reference simulates with. */
    long seed() {
        return seed;
    }
}

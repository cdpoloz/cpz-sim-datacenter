package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.Objects;

/**
 * The runnable tick of one room: its clock, its engine and its registered composition.
 *
 * <p>One session owns the simulation of a single room and nothing else. It creates a new
 * {@link SimulationClock} and a new {@link SimulationEngine} of its own, so two sessions never share a
 * clock, an engine or a registered system, and a later site coordinator can advance them one by one.
 *
 * <h2>Pairing a definition with its model</h2>
 * <p><b>Precondition:</b> {@code datacenter} is the model built from {@code room.definition()} and from no
 * other. A {@link Datacenter} carries no room code, so this association cannot be checked here and is not
 * guessed: nothing is inferred by comparing locations, names or counts, because rooms are allowed to
 * repeat all of them. The caller that assembles the sessions is responsible for pairing each room with
 * its own model through the map {@link DatacenterSiteFactory} returns, which keys the models by
 * {@link RoomCode}.
 *
 * <p>The session <b>adopts</b> the model and the input sources for its exclusive use. It does not copy
 * them, does not rebuild the model and does not validate the definition again: the site factory already
 * validated it and built the model. Sharing either of them with another session would break that
 * exclusivity.
 *
 * <h2>Construction does not advance anything</h2>
 * <p>Registration never advances the clock, so a new session sits at tick index {@code 0} with zero
 * elapsed time and the requested step duration. No workload or power sample is read while building, and
 * no history is recorded. The first advance is the consumer's decision: this class calls neither
 * {@code step()} nor {@code reset()} on its own.
 *
 * <h2>Failure</h2>
 * <p>Foundation advances the clock before it runs the systems, so <b>the clock alone does not prove that
 * a tick completed</b>: an index of {@code n} only means {@code n} advances were started. A failing
 * system propagates its exception to the caller of {@link #step()}, after the clock has already moved and
 * after the stages before it have already mutated the model. There is no rollback and no retry, so a
 * session whose {@code step()} has failed must not be used again. Detecting the desynchronization,
 * containing it, withholding partial results and recovering are the work of MS04.
 *
 * @author CPZ
 */
final class RoomSimulationSession {

    private final RoomCode roomCode;
    private final Datacenter datacenter;
    private final SimulationEngine engine;
    private final DatacenterSimulationComposition composition;

    /**
     * Assembles the tick of one room on a clock and an engine of its own.
     *
     * @param room validated room, which supplies both the identity and the definition
     * @param datacenter model built from {@code room.definition()}, adopted for exclusive use
     * @param timeStep simulated duration of one step
     * @param workloadSource authoritative workload, required by {@code UTILIZATION_DRIVEN}
     * @param serverPowerInputSource authoritative power, required by {@code POWER_DRIVEN}
     *
     * @throws NullPointerException if {@code room}, {@code datacenter} or {@code timeStep} is
     *         {@code null}, or if the source the configured input mode requires is missing
     * @throws IllegalArgumentException if {@code timeStep} is zero or negative, or if the definition is
     *         incompatible with the interactive composition, for instance when it declares no cooling
     */
    RoomSimulationSession(
            RoomScopedDatacenterDefinition room,
            Datacenter datacenter,
            Duration timeStep,
            WorkloadSource workloadSource,
            ServerPowerInputSource serverPowerInputSource
    ) {
        Objects.requireNonNull(room, "room cannot be null");
        this.datacenter = Objects.requireNonNull(datacenter, "datacenter cannot be null");
        this.roomCode = room.roomCode();
        this.engine = new SimulationEngine(new SimulationClock(timeStep));
        this.composition = new DatacenterSimulationCompositionFactory()
                .register(engine, room.definition(), datacenter, workloadSource, serverPowerInputSource);
    }

    /**
     * Returns the identity this room declared, taken from {@code room.roomCode()}.
     *
     * @return the room code of this session
     */
    RoomCode roomCode() {
        return roomCode;
    }

    /**
     * Returns the adopted model, the live instance the registered systems mutate.
     *
     * @return the model this session advances
     */
    Datacenter datacenter() {
        return datacenter;
    }

    /**
     * Returns the registered composition, for the effective systems and the per-tick captures.
     *
     * @return the composition registered on this session's engine
     */
    DatacenterSimulationComposition composition() {
        return composition;
    }

    /**
     * Returns the current tick without advancing anything.
     *
     * @return the tick of this room's own clock
     */
    SimulationTick currentTick() {
        return engine.currentTick();
    }

    /**
     * Advances this room exactly one tick.
     *
     * @return the tick the engine produced
     *
     * @throws RuntimeException propagated unchanged from a failing system; see the class note on failure
     */
    SimulationTick step() {
        return engine.step();
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerGroupDefinition;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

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
 * <h2>Capturing the current step</h2>
 * <p>{@link #captureCurrentStep()} hands back the complete snapshot of the last local step that
 * <b>completed</b>, for as long as that step is still the state of the room. Advancing and capturing stay
 * separate operations: a capture never steps, and a step never captures. Because the session tracks the
 * tick its own {@code step()} returned, and not the reading of its clock, a half-applied advance can never
 * be presented as a finished step.
 *
 * <p>Both operations refuse to answer from inside an advance of this session, which is where an input
 * source runs: {@link #step()} because a second advance would move the clock past the one in progress,
 * and {@link #captureCurrentStep()} because the tick is only half applied. That is the single restriction
 * on when they may be called; sequential use is unrestricted, and nothing here coordinates two sessions
 * or offers any guarantee across threads.
 *
 * @author CPZ
 */
final class RoomSimulationSession {

    private final RoomCode roomCode;
    private final Datacenter datacenter;
    private final SimulationEngine engine;
    private final DatacenterSimulationComposition composition;

    /** Bound once over this room's own model and registered systems; writes to no history. */
    private final Function<SimulationTick, DatacenterSimulationStepSnapshot> stepSnapshotCapture;

    /**
     * The last tick {@link #step()} returned normally, or {@code null} while the room sits at the origin.
     *
     * <p>Written only after the engine returns, which is what makes it evidence of a completed step
     * rather than of a started one.
     */
    private SimulationTick lastCompletedTick;

    /** Set while {@link #step()} is running, so a capture from inside an advance is rejected. */
    private boolean advancing;

    /** Set when an advance did not finish; never cleared, because this class recovers from nothing. */
    private boolean failedToAdvance;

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
        this.stepSnapshotCapture = DatacenterSimulationHistoryRecorder.stepSnapshotCapture(
                new EnergyConsumptionSnapshotProvider(datacenter, composition.energySystem()),
                new TemperatureSnapshotProvider(datacenter, composition.temperatureSystem(),
                        composition.temperatureSystemOptions()),
                new HealthSnapshotProvider(datacenter, composition.healthSystem(),
                        composition.temperatureSystem()),
                new DatacenterOperationalSnapshotProvider(datacenter, serverGroups(room.definition(), datacenter)),
                composition::coolingSnapshot,
                composition::coupledThermalSnapshot);
    }

    /**
     * Returns the operational groups of this room, one per hot aisle its layout declares.
     *
     * <p>A group holds the servers this room has <b>installed</b> in the columns of its aisle, resolved
     * from the adopted model, so a column whose racks carry no server yields an admitted empty group
     * instead of an error. A layout that declares no hot aisle yields no group at all, which is a valid
     * configuration and leaves the operational snapshot without group aggregates.
     *
     * <p>The declared aisles are kept as they are: same order, same codes and nothing invented. Codes are
     * unique and non-blank, and a column belongs to at most one aisle, because the configuration
     * validator already rejects anything else before a model exists; this method adds no rule of its own
     * and so cannot reject a configuration that used to be valid.
     *
     * <p>Codes and locations are local to one room and two rooms may repeat all of them. Nothing here
     * carries a {@link RoomCode}: associating a capture with the room that produced it stays outside the
     * snapshot.
     */
    private static List<ServerGroupDefinition> serverGroups(DatacenterDefinition definition, Datacenter datacenter) {
        List<HotAisleDefinition> hotAisles = definition.layout().hotAisles();
        if (hotAisles == null) return List.of();
        return hotAisles.stream()
                .map(hotAisle -> new ServerGroupDefinition(hotAisle.code(), datacenter.getServers().stream()
                        .map(Server::getLocation)
                        .filter(location -> hotAisle.columns().contains(location.column()))
                        .collect(Collectors.toUnmodifiableSet())))
                .toList();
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
     * <p>A successful advance returns the tick the engine produced, and a failing system propagates its
     * own exception, unwrapped and unreplaced: nothing is caught here. What the call adds is bookkeeping
     * for {@link #captureCurrentStep()}: the tick is remembered only once the engine has returned it, and
     * an advance that ends abruptly, by exception or by error, marks this session as failed for good.
     *
     * <h2>Not reentrant</h2>
     * <p>It cannot be called from inside another advance of <b>this same session</b>, which is where an
     * input source runs. Foundation moves the clock before it runs the systems, so a nested advance would
     * move it a second time while the outer one is still half-way through its own tick: the outer advance
     * would then finish on a clock that has run past it, and the tick it recorded as completed would no
     * longer describe the state of the room. Such a call is rejected <b>before anything is touched</b> —
     * no field, no clock, no system — so the outer advance keeps its own protection and finishes, or
     * fails, exactly as it would have.
     *
     * <p>What the source does with the rejection is its own business. Handling it and returning a valid
     * sample leaves the outer advance free to complete normally; letting it travel makes the outer advance
     * fail like any other failing stage, which leaves this session unusable for captures. There is no
     * rollback, no retry and no local recovery either way.
     *
     * <p>This is the only restriction the method adds. Sequential advances are unchanged, including the
     * ones that follow a failure, and nothing here locks, coordinates or synchronizes anything: two
     * sessions never see each other, and a session is used from a single thread.
     *
     * @return the tick the engine produced
     *
     * @throws IllegalStateException if this session is already advancing, thrown before the clock or any
     *         field of this session is touched
     * @throws RuntimeException propagated unchanged from a failing system; see the class note on failure
     */
    SimulationTick step() {
        if (advancing)
            throw new IllegalStateException("room '" + roomCode.value() + "' is already advancing and"
                    + " cannot be advanced again from inside that advance");
        advancing = true;
        boolean completed = false;
        try {
            SimulationTick produced = engine.step();
            lastCompletedTick = produced;
            completed = true;
            return produced;
        } finally {
            advancing = false;
            if (!completed) failedToAdvance = true;
        }
    }

    /**
     * Captures the complete snapshot of the last local step that completed.
     *
     * <p>The snapshot carries the index and the elapsed time of that step, taken from the tick
     * {@link #step()} returned and from no other reading, so fractional seconds and the configured
     * {@link Duration} are represented exactly as the engine produced them. It is the full step: energy,
     * temperature, health, the operational view with this room's hot-aisle groups, and the room cooling,
     * rack cooling, room air and facility energy captures whenever the composition published them. An
     * absent capture stays absent and is never filled in with zeros, and a capture that fails propagates
     * its exception instead of returning a partial result.
     *
     * <p>Capturing <b>does not advance</b> anything: no system runs, no input source or random generator
     * is consumed, no history is written and the physical state is left untouched. Nothing is cached
     * either, so two captures over the same state read everything again and yield equivalent values,
     * while a snapshot already handed out keeps its own values however far the room advances afterwards.
     *
     * <p>Three situations have no current step to show, and all three are refused rather than answered
     * with something that looks like one:</p>
     * <ul>
     *   <li>at the origin, before the first successful advance. The clock standing at {@code n} proves
     *       only that {@code n} advances were started, so it is never read as evidence of a step;</li>
     *   <li>from inside an advance, where the model is half-way through the tick. An input observer runs
     *       exactly there;</li>
     *   <li>after an advance that failed, because the stages that ran before the failure already mutated
     *       the model and nothing undoes them. This session never recovers from that on its own: only
     *       rebuilding it gives a room that can be captured again.</li>
     * </ul>
     *
     * @return the complete snapshot of the current step of this room
     *
     * @throws IllegalStateException if this room has completed no step, is advancing, or failed to
     *         advance
     * @throws RuntimeException propagated unchanged from a failing provider or capture
     */
    DatacenterSimulationStepSnapshot captureCurrentStep() {
        if (advancing)
            throw new IllegalStateException("room '" + roomCode.value() + "' cannot be captured while it is"
                    + " advancing: the tick in progress has not completed");
        if (failedToAdvance)
            throw new IllegalStateException("room '" + roomCode.value() + "' failed to advance and cannot be"
                    + " captured: its model may hold a partially applied tick");
        if (lastCompletedTick == null)
            throw new IllegalStateException("room '" + roomCode.value() + "' has completed no step yet and has"
                    + " no current step to capture");
        return stepSnapshotCapture.apply(lastCompletedTick);
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The single owner of the simulation sessions of one site.
 *
 * <p>A coordinator takes a site, a time step and a seed policy, assembles the sessions of every room
 * <b>once</b> through {@link DatacenterSiteSessionFactory} and keeps them for itself. It is the only
 * object that holds them, it never hands them out, and it never shares them with another coordinator:
 * each instance assembles its own, so two coordinators built from the same arguments own two disjoint
 * sets of models, engines, compositions and input sources.
 *
 * <h2>Construction and advance</h2>
 * <p>Construction ends with the site ready at the origin of its logical time and with every room
 * standing still: nothing is advanced, no sample is read, no capture is taken and no history recorded.
 * From there, {@link #step()} advances the whole site exactly one tick, and it is the only way the site
 * moves. The arguments are kept as received, so a later phase can rebuild every session from the
 * original definition, the step and the policy, without reading a file again.
 *
 * <p><b>Sequential and single-threaded.</b> One {@code step()} visits the rooms one after another, in
 * declaration order, on the calling thread. There is no parallelism, no speculative execution and no
 * second engine, and an instance must be used from a single thread: nothing here is synchronized.
 *
 * <h2>Global time and the meaning of tick zero</h2>
 * <p>{@link #lastCompletedTick()} is the logical time of the <em>site</em>: the last global advance that
 * completed on every room. It is held apart from the live clocks of the rooms, which are private to the
 * sessions, and it is not delegated to the clock of any single room. Index {@code 0} with zero elapsed
 * time is the <b>origin</b>, not a tick that ran: no system has executed, no sample has been read and
 * no result has been published. The step is readable from {@link SimulationTick#deltaTime()}, which is
 * the same duration every room advances with.
 *
 * <p>Foundation advances a clock before it runs the systems, so equal indices never prove that a tick
 * finished: a room can fail with its own clock already standing on the requested tick. That is why the
 * site keeps its own value instead of reading one of the rooms, and why only a complete, verified
 * traversal confirms it.
 *
 * <h2>States</h2>
 * <p>{@link State} declares the three states of the site. A successful construction reaches
 * {@link State#READY}; the first successful advance reaches {@link State#ACTIVE} and later ones keep it;
 * a failing attempt reaches {@link State#FAILED} and stops the site. A failed <em>construction</em>
 * produces no coordinator at all: it throws, exactly as the assembly stage does, and never a
 * {@code FAILED} instance.
 *
 * <h2>Confirming time is not undoing work</h2>
 * <p>Confirming the global tick and restoring internal state are different things, and this class only
 * does the first. When an attempt fails, the rooms that already advanced keep their mutated models and
 * their moved clocks, and the failing room keeps whatever its systems left behind: there is no rollback,
 * no retry and no compensation. What is protected is the <em>published</em> logical time, which stays on
 * the last tick that completed everywhere. Recovering a desynchronized site is not possible here.
 *
 * <h2>Limits of this phase</h2>
 * <p>The observable guarantee is the state and the confirmed tick, and nothing else. Structured
 * diagnostics and a specific exception, rebuilding, snapshots and their publication, history and replay
 * are not part of it. This class stays internal to the package.
 *
 * @author CPZ
 */
final class DatacenterSiteCoordinator {

    /**
     * Lifecycle of a site.
     *
     * <p>{@code READY} is the initial state: everything is assembled and nothing has advanced.
     * {@code ACTIVE} is reached by the first global advance that completes on every room, and kept by
     * the following ones. {@code FAILED} is reached by a failing attempt and is terminal here: it stops
     * the whole site and rejects any further advance, because recovery belongs to a later phase.
     */
    enum State {

        /** Assembled at the origin of time; no room has advanced. */
        READY,

        /** At least one global advance has completed. */
        ACTIVE,

        /** An attempt failed; the site is stopped and rejects any further advance. */
        FAILED
    }

    /**
     * The three arguments the site was built from, kept verbatim so a later phase can rebuild every
     * session from them alone, without reading any file again. {@code timeStep} and {@code seedPolicy}
     * are not read yet: rebuilding is not part of MS04a.
     */
    private final DatacenterSiteDefinition site;
    private final Duration timeStep;
    private final RoomSeedPolicy seedPolicy;

    /** The owned sessions, in declaration order and keyed by room code; never exposed. */
    private final Map<RoomCode, RoomSimulationSession> sessions;

    /** Mutable because a later phase advances them; neither has a setter in MS04a. */
    private SimulationTick lastCompletedTick;
    private State state;

    /**
     * Assembles a site and leaves it ready at the origin of its logical time.
     *
     * <p>The three arguments are validated and used by {@link DatacenterSiteSessionFactory}, whose
     * exceptions, diagnostics and causes are propagated unchanged. Nothing is defaulted here: there is
     * no implicit step, no configuration path and no session supplied from outside. The site definition
     * and the seed policy are already immutable, so they are kept as received instead of being copied.
     *
     * @param site site to own, validated as a whole by the assembly stage
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     *
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if {@code timeStep} is zero or negative, or if an override names
     *         a room the site does not declare
     * @throws DatacenterConfigValidationException if any room of the site is physically invalid,
     *         carrying the diagnostics of every failing room
     * @throws DatacenterBuildException if a room cannot be built or assembled, naming its zero-based
     *         index and its room code and keeping the original failure as the cause
     * @throws IllegalStateException if the assembled sessions do not match the site declaration, which
     *         would mean the assembly stage broke its own contract
     */
    DatacenterSiteCoordinator(DatacenterSiteDefinition site, Duration timeStep, RoomSeedPolicy seedPolicy) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory());
    }

    /**
     * Assembles a site whose workload reads are reported to an observer.
     *
     * <p>Same construction as the three-argument form in every other respect, and with the same real
     * sources: the observer neither supplies nor replaces them, and it is not part of the configuration
     * of the site. It only learns, by value, which room read at which tick, which is how code inside
     * the package can watch a traversal or make a room fail in a controlled way.
     *
     * <p>Observation is synchronous and not reentrant: it happens on the thread advancing the site,
     * inside a read, and an observer must not advance anything from within it.
     *
     * @param site site to own, validated as a whole by the assembly stage
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param workloadReadObserver observer notified on every effective workload read
     *
     * @throws NullPointerException if any argument is {@code null}
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            WorkloadReadObserver workloadReadObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(workloadReadObserver));
    }

    /**
     * Assembles the site with a given assembly stage and fixes the origin of its logical time.
     *
     * <p>The one place where the sessions are built, the arguments are kept and the site is checked,
     * shared by both public forms. Nothing is published until it returns: no reference to this
     * coordinator escapes, and the state becomes {@code READY} only after the checks pass.
     */
    private DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            DatacenterSiteSessionFactory sessionFactory
    ) {
        this.sessions = sessionFactory.create(site, timeStep, seedPolicy);
        this.site = site;
        this.timeStep = timeStep;
        this.seedPolicy = seedPolicy;
        this.lastCompletedTick = new SimulationTick(0L, Duration.ZERO, timeStep);
        requireConsistentAssembly();
        this.state = State.READY;
    }

    /**
     * Returns the current state of the site.
     *
     * @return {@link State#READY} after a successful construction
     */
    State state() {
        return state;
    }

    /**
     * Returns the logical time of the site: the last global advance that completed on every room.
     *
     * <p>After construction this is the origin, index {@code 0} with zero elapsed time, which means no
     * tick has run. The common step is {@link SimulationTick#deltaTime()}.
     *
     * @return the last completed global tick, never {@code null}
     */
    SimulationTick lastCompletedTick() {
        return lastCompletedTick;
    }

    /**
     * Returns the codes of the rooms this coordinator owns, in declaration order.
     *
     * <p>The list is immutable and is built from the owned sessions, the single source of truth, so it
     * cannot disagree with them and no derived copy is stored. It carries identities only: no session,
     * model, engine, composition or input source is reachable through it.
     *
     * @return an immutable list of room codes in declaration order
     */
    List<RoomCode> roomCodes() {
        return List.copyOf(sessions.keySet());
    }

    /**
     * Advances the whole site exactly one tick.
     *
     * <p>One call is one attempt, and an attempt either confirms a new global tick or fails. The site
     * must be {@link State#READY} or {@link State#ACTIVE}: a {@code FAILED} site rejects the call
     * before any room is touched, and that rejection is not an attempt, so it changes nothing.
     *
     * <p>The attempt starts from the last confirmed global tick, computes the next one with exact
     * arithmetic, requires every room to stand exactly on that confirmed tick, and only then advances
     * the rooms one by one in declaration order, checking each one landed where it was asked to. The
     * global tick is confirmed last, after every room has returned normally and been verified: a
     * complete, verified traversal is what proves the tick finished.
     *
     * <p>On failure the site becomes {@code FAILED}, the last confirmed global tick is left untouched
     * and the original exception is propagated with its cause. The rooms are neither rewound nor
     * retried, and the rooms after the failing one are not visited; see the class note on confirming
     * time versus undoing work. A thermal alert or an {@code OFFLINE} server is a valid simulated state,
     * not a failure: only an exception is.
     *
     * @return the global tick this call confirmed, equal to what {@link #lastCompletedTick()} returns
     *         from now on
     *
     * @throws IllegalStateException if the site is already {@code FAILED}, if a room does not stand on
     *         the last confirmed global tick, or if a room does not land on the requested one
     * @throws ArithmeticException if the next index or the next elapsed time would overflow
     * @throws RuntimeException propagated unchanged from a failing room; see the class note on failure
     */
    SimulationTick step() {
        if (state == State.FAILED)
            throw new IllegalStateException("the site failed on the global tick after "
                    + lastCompletedTick.index() + " and cannot advance");
        try {
            SimulationTick target = nextTick();
            requireRoomsAt(lastCompletedTick, "is not at the last confirmed global tick");
            advanceRooms(target);
            return confirm(target);
        } catch (RuntimeException exception) {
            state = State.FAILED;
            throw exception;
        }
    }

    /**
     * Returns the tick this attempt asks every room for.
     *
     * <p>Computed from the last confirmed global tick alone, never from a room clock, and with exact
     * arithmetic: the index through {@link Math#incrementExact(long)} and the elapsed time through
     * {@link Duration#plus(Duration)}, both of which throw instead of wrapping around. The delta is the
     * common step, unchanged. Durations are compared and accumulated as {@link Duration}; no
     * {@code double} takes part in it.
     *
     * @return the requested tick
     *
     * @throws ArithmeticException if the index or the elapsed time would overflow, which fails the
     *         attempt before any room is advanced
     */
    private SimulationTick nextTick() {
        return new SimulationTick(
                Math.incrementExact(lastCompletedTick.index()),
                lastCompletedTick.elapsedTime().plus(timeStep),
                timeStep);
    }

    /**
     * Advances every room once, in declaration order, verifying each one before moving to the next.
     *
     * <p>Each session is asked for exactly one step. A room counts as completed only when its
     * {@code step()} returns normally with the requested tick <em>and</em> its own clock then reports
     * the same tick; both are checked because the returned value and the live clock are two different
     * observations. The first disagreement names the room, the expected value and the observed one and
     * stops the traversal immediately, leaving the remaining rooms untouched. An exception from a room
     * stops it just the same, even if the clocks happened to agree.
     *
     * @param target the tick every room is asked for
     *
     * @throws IllegalStateException if a room does not land on {@code target}
     * @throws RuntimeException propagated unchanged from a failing room
     */
    private void advanceRooms(SimulationTick target) {
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomCode code = entry.getKey();
            RoomSimulationSession session = entry.getValue();
            SimulationTick produced = session.step();
            if (!target.equals(produced))
                throw new IllegalStateException("room '" + code.value() + "' returned an unexpected tick:"
                        + " expected " + target + ", found " + produced);
            SimulationTick observed = session.currentTick();
            if (!target.equals(observed))
                throw new IllegalStateException("room '" + code.value() + "' did not land on the requested"
                        + " tick: expected " + target + ", found " + observed);
        }
    }

    /**
     * Confirms a tick the whole site completed.
     *
     * <p>Reached only after every room returned normally and was verified. It publishes the new logical
     * time of the site and moves {@code READY} to {@code ACTIVE}, or keeps {@code ACTIVE}.
     *
     * @param tick the verified tick
     * @return the confirmed tick
     */
    private SimulationTick confirm(SimulationTick tick) {
        lastCompletedTick = tick;
        state = State.ACTIVE;
        return lastCompletedTick;
    }

    /**
     * Checks what the site owes its own declaration before it is considered ready.
     *
     * <p>Room construction, physical validation and seed resolution are already guaranteed by the
     * assembly stage and are not repeated. What is checked here is the agreement between the three:
     * the assembled codes and their order against the declaration, each key against the identity of the
     * session it holds, and the temporal start of every room against the global origin.
     *
     * <p>The temporal part is the same check an attempt makes before advancing, so both go through
     * {@link #requireRoomsAt(SimulationTick, String)}; only the phrase that explains the disagreement
     * differs.
     *
     * @throws IllegalStateException if any of those invariants does not hold
     */
    private void requireConsistentAssembly() {
        List<RoomCode> declared = site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList();
        List<RoomCode> assembled = roomCodes();
        if (!declared.equals(assembled))
            throw new IllegalStateException("assembled rooms do not match the site declaration: declared "
                    + codes(declared) + ", assembled " + codes(assembled));

        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomCode code = entry.getKey();
            RoomSimulationSession session = entry.getValue();
            if (!code.equals(session.roomCode()))
                throw new IllegalStateException("room '" + code.value() + "' holds the session of room '"
                        + session.roomCode().value() + "'");
        }
        requireRoomsAt(lastCompletedTick, "does not start at the initial tick");
    }

    /**
     * Requires every room to stand exactly on an expected tick.
     *
     * <p>The three components are compared at once, by {@link SimulationTick} equality: index, elapsed
     * time and delta, as exact values and never as seconds in {@code double}. A single disagreement
     * invalidates the whole check, so an attempt that would start from an inconsistent site never
     * advances a room.
     *
     * @param expected tick every room must stand on
     * @param disagreement phrase describing what the mismatch means, used in the failure message
     *
     * @throws IllegalStateException if a room stands on a different tick
     */
    private void requireRoomsAt(SimulationTick expected, String disagreement) {
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            SimulationTick tick = entry.getValue().currentTick();
            if (!expected.equals(tick))
                throw new IllegalStateException("room '" + entry.getKey().value() + "' " + disagreement
                        + ": expected " + expected + ", found " + tick);
        }
    }

    /** Renders room codes for a failure message, without exposing anything they key. */
    private static String codes(List<RoomCode> rooms) {
        return rooms.stream().map(RoomCode::value).toList().toString();
    }
}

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
 * <h2>What this phase does</h2>
 * <p>Construction ends with the site ready at the origin of its logical time and with every room
 * standing still. Nothing is advanced: no {@code step()}, no {@code reset()}, no sample read, no capture
 * and no history recorded. The arguments are kept as received, so a later phase can rebuild every
 * session from the original definition, the step and the policy, without reading a file again.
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
 * finished. That is precisely why the site keeps its own value instead of reading one of the rooms.
 *
 * <h2>States</h2>
 * <p>{@link State} declares the three states of the site. A successful construction can only reach
 * {@link State#READY}: {@link State#ACTIVE} and {@link State#FAILED} are reachable only through an
 * advance, which does not exist yet. A failed construction produces no coordinator at all; it throws,
 * exactly as the assembly stage does, and never a {@code FAILED} instance.
 *
 * <h2>Limits of MS04a</h2>
 * <p>Advancing the site, operational transitions, publishing results, execution diagnostics, restart,
 * snapshots, history and replay are not part of this phase. This class stays internal to the package.
 *
 * @author CPZ
 */
final class DatacenterSiteCoordinator {

    /**
     * Lifecycle of a site.
     *
     * <p>{@code READY} is the initial state and the only one a successful construction reaches:
     * everything is assembled and nothing has advanced. {@code ACTIVE} is reached by the first
     * successful global advance, and {@code FAILED} by an engine failure, which stops the whole site.
     * Both transitions belong to a later phase.
     */
    enum State {

        /** Assembled at the origin of time; no room has advanced. */
        READY,

        /** At least one global advance has completed. */
        ACTIVE,

        /** An advance failed; the site is stopped until it is recovered. */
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
        this.sessions = new DatacenterSiteSessionFactory().create(site, timeStep, seedPolicy);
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
     * Checks what the site owes its own declaration before it is considered ready.
     *
     * <p>Room construction, physical validation and seed resolution are already guaranteed by the
     * assembly stage and are not repeated. What is checked here is the agreement between the three:
     * the assembled codes and their order against the declaration, each key against the identity of the
     * session it holds, and the temporal start of every room against the global origin.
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
            SimulationTick tick = session.currentTick();
            if (!lastCompletedTick.equals(tick))
                throw new IllegalStateException("room '" + code.value() + "' does not start at the initial"
                        + " tick: expected " + lastCompletedTick + ", found " + tick);
        }
    }

    /** Renders room codes for a failure message, without exposing anything they key. */
    private static String codes(List<RoomCode> rooms) {
        return rooms.stream().map(RoomCode::value).toList().toString();
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The single owner of the simulation sessions of one site.
 *
 * <p>A coordinator takes a site, a time step and a seed policy, assembles the sessions of every room
 * <b>once</b> through {@link DatacenterSiteSessionFactory} and keeps them for itself. It is the only
 * object that holds them, it never hands them out, and it never shares them with another coordinator:
 * each instance assembles its own, so two coordinators built from the same arguments own two disjoint
 * sets of models, engines, compositions and input sources.
 *
 * <h2>Construction, advance and restart</h2>
 * <p>Construction ends with the site ready at the origin of its logical time and with every room
 * standing still: nothing is advanced, no sample is read, no capture is taken and no history recorded.
 * From there, {@link #step()} advances the whole site exactly one tick, and it is the only way the site
 * moves. {@link #restart()} takes it back to that origin by <b>rebuilding</b> every session from the
 * original definition, the step and the policy, which are kept as received: no file is read again, no
 * seed changes, and the previous sessions are dropped rather than reset.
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
 * a failing attempt reaches {@link State#FAILED}, which stops the site but is <b>not terminal</b>: a
 * successful {@link #restart()} brings it back to {@code READY} from there, and from any other state.
 *
 * <h2>Three kinds of failure</h2>
 * <ul>
 *   <li><b>Building a site</b> throws the exception of the assembly stage, with its own type, message
 *       and cause, and produces <em>no coordinator at all</em>: never a {@code FAILED} instance;</li>
 *   <li><b>Advancing</b> throws a {@link DatacenterSiteCoordinationException} carrying a
 *       {@link SiteStepFailure} and the original exception as its cause, and leaves the site
 *       {@code FAILED} with the last confirmed tick untouched;</li>
 *   <li><b>Restarting</b> propagates the original exception <em>unwrapped</em>, leaves the site
 *       {@code FAILED} with its previous sessions, tick and advance diagnosis untouched, and records a
 *       {@link SiteRestartFailure} of its own.</li>
 * </ul>
 * <p>A call rejected because the site is {@code FAILED}, or a restart asked for from inside an advance,
 * is none of the three: it is not an attempt, it touches nothing and it replaces no diagnosis.
 *
 * <h2>Confirming time is not undoing work</h2>
 * <p>Confirming the global tick and restoring internal state are different things, and this class only
 * does the first. When an attempt fails, the rooms that already advanced keep their mutated models and
 * their moved clocks, and the failing room keeps whatever its systems left behind: there is no rollback,
 * no retry and no compensation. What is protected is the <em>published</em> logical time, which stays on
 * the last tick that completed everywhere. A desynchronized site is not repaired room by room either:
 * {@link #restart()} replaces every session at once, which is a new run from the origin, not a recovery
 * of the one that failed.
 *
 * <h2>What a failed attempt leaves behind</h2>
 * <p>A failing attempt throws a {@link DatacenterSiteCoordinationException} whose cause is the original
 * exception, and keeps the same immutable {@link SiteStepFailure} in {@link #lastFailure()}. The
 * diagnosis says where the attempt was, what it had confirmed, what it was asking for, which room was
 * involved, which rooms had completed and which had not, and the type and message of the cause. It is
 * read by field; its message is for a person. A later call rejected because the site is
 * {@code FAILED} is not an attempt and never replaces it, and a failed restart records its own
 * {@link SiteRestartFailure} instead, so the two diagnoses never overwrite each other.
 *
 * <h2>Limits of this phase</h2>
 * <p>The observable guarantee is the state, the confirmed tick and the two diagnoses, and nothing else.
 * Recovering one room on its own, snapshots and their publication, history and replay are not part of
 * it. This class stays internal to the package.
 *
 * @author CPZ
 */
final class DatacenterSiteCoordinator {

    /**
     * Lifecycle of a site.
     *
     * <p>{@code READY} is the initial state, and the state a successful {@link #restart()} leaves:
     * everything is assembled and nothing has advanced. {@code ACTIVE} is reached by the first global
     * advance that completes on every room, and kept by the following ones. {@code FAILED} is reached
     * by a failing advance or by a failing restart; it stops the whole site and rejects any further
     * advance, but a successful restart leaves it.
     */
    enum State {

        /** Assembled at the origin of time; no room has advanced. */
        READY,

        /** At least one global advance has completed. */
        ACTIVE,

        /** An advance or a restart failed; the site is stopped until a restart rebuilds it. */
        FAILED
    }

    /**
     * The three arguments the site was built from, kept verbatim so {@link #restart()} can rebuild
     * every session from them alone, without reading any file again. They are the whole basis of a
     * rebuild: no seed, override, configuration or duration ever changes.
     */
    private final DatacenterSiteDefinition site;
    private final Duration timeStep;
    private final RoomSeedPolicy seedPolicy;

    /**
     * The assembly stage, kept configured as the constructor left it, so a rebuild produces sessions
     * of exactly the same shape, observed or not. It holds no model and no session of its own, so
     * keeping it retains nothing from the run it built.
     */
    private final DatacenterSiteSessionFactory sessionFactory;

    /**
     * The owned sessions, in declaration order and keyed by room code; never exposed. Replaced as a
     * whole by a successful restart, and never mutated entry by entry.
     */
    private Map<RoomCode, RoomSimulationSession> sessions;

    /** Mutable because an advance moves them and a restart resets them; none of them has a setter. */
    private SimulationTick lastCompletedTick;
    private State state;
    private SiteStepFailure lastFailure;
    private SiteRestartFailure lastRestartFailure;

    /**
     * Set while {@link #step()} is running, so that a reentrant {@link #step()} or {@link #restart()}
     * can be rejected.
     *
     * <p>An observer is called inside a read, in the middle of a traversal: some rooms have already
     * completed the tick, the one being read has had its clock advanced by foundation, and the rest
     * have not started. Nothing may be started from there. A nested advance would see that half-moved
     * site as desynchronized, blame a room that is doing exactly what it was asked to, and on its way
     * out would clear this very flag and leave the outer advance unprotected; a nested rebuild would
     * replace the sessions the traversal is walking.
     *
     * <p>It is not a state of the site, nothing outside this class can see it, and it is not a lock: a
     * coordinator is used from a single thread. Only the outermost advance clears it, in its
     * {@code finally}, because a rejected call never sets it.
     */
    private boolean advancing;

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
        Map<RoomCode, RoomSimulationSession> assembled = sessionFactory.create(site, timeStep, seedPolicy);
        SimulationTick origin = new SimulationTick(0L, Duration.ZERO, timeStep);
        requireConsistentAssembly(site, assembled, origin);
        this.sessions = assembled;
        this.site = site;
        this.timeStep = timeStep;
        this.seedPolicy = seedPolicy;
        this.sessionFactory = sessionFactory;
        this.lastCompletedTick = origin;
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
        return roomCodesOf(sessions);
    }

    /** Returns the codes of a set of sessions, in its own order, as an immutable list. */
    private static List<RoomCode> roomCodesOf(Map<RoomCode, RoomSimulationSession> rooms) {
        return List.copyOf(rooms.keySet());
    }

    /**
     * Advances the whole site exactly one tick.
     *
     * <p>One call is one attempt, and an attempt either confirms a new global tick or fails. The site
     * must be {@link State#READY} or {@link State#ACTIVE}: a {@code FAILED} site rejects the call
     * before any room is touched, and that rejection is not an attempt, so it changes nothing.
     *
     * <p><b>Not reentrant.</b> It cannot be called from inside another advance, which is where an
     * observer runs. Such a call is rejected before an attempt exists: it looks at no room, advances
     * nothing, diagnoses nothing, and leaves the state, the confirmed tick and the protection of the
     * advance already in progress untouched, so only that outer advance ever releases it. If the
     * observer lets the rejection escape, the outer attempt treats it as any other failure of that
     * read; if it swallows it and returns normally, the outer attempt carries on and can still confirm
     * its tick.
     *
     * <p>The attempt starts from the last confirmed global tick, computes the next one with exact
     * arithmetic, requires every room to stand exactly on that confirmed tick, and only then advances
     * the rooms one by one in declaration order, checking each one landed where it was asked to. The
     * global tick is confirmed last, after every room has returned normally and been verified: a
     * complete, verified traversal is what proves the tick finished.
     *
     * <p>On failure the site becomes {@code FAILED}, the last confirmed global tick is left untouched,
     * a {@link SiteStepFailure} describing the attempt is retained and thrown inside a
     * {@link DatacenterSiteCoordinationException} whose direct cause is the original exception, wrapped
     * exactly once. The rooms are neither rewound nor retried, and the rooms after the failing one are
     * not visited; see the class note on confirming time versus undoing work. A thermal alert or an
     * {@code OFFLINE} server is a valid simulated state, not a failure: only an exception is.
     *
     * @return the global tick this call confirmed, equal to what {@link #lastCompletedTick()} returns
     *         from now on
     *
     * @throws IllegalStateException if the site is already advancing, or if it is {@code FAILED};
     *         thrown before any room is touched and without replacing the diagnosis of a failed attempt
     * @throws DatacenterSiteCoordinationException if the attempt fails, carrying the diagnosis and the
     *         original exception as its cause
     */
    SimulationTick step() {
        if (advancing)
            throw new IllegalStateException("the site is already advancing and cannot be advanced again"
                    + " from inside that advance");
        if (state == State.FAILED)
            throw new IllegalStateException("the site failed and cannot advance until it is restarted;"
                    + " last confirmed global tick " + lastCompletedTick.index());
        StepAttempt attempt = new StepAttempt();
        advancing = true;
        try {
            SimulationTick target = attempt.targetComputed(nextTick());
            requireRoomsAt(sessions, lastCompletedTick,
                    "is not at the last confirmed global tick", attempt);
            advanceRooms(target, attempt);
            return confirm(target);
        } catch (RuntimeException exception) {
            state = State.FAILED;
            lastFailure = attempt.diagnose(lastCompletedTick, roomCodes(), exception);
            throw new DatacenterSiteCoordinationException(lastFailure, exception);
        } finally {
            advancing = false;
        }
    }

    /**
     * Rebuilds the whole site and leaves it ready at the origin of its logical time.
     *
     * <p>A restart is a <b>reconstruction, not a rewind</b>. Every room gets a new session, with a new
     * model, a new engine, new systems and new input sources, built from the original definition, the
     * original time step and the original seed policy, which are the whole basis of the rebuild: no
     * file is read again and no seed, override, configuration or duration changes. The previous
     * sessions are dropped as a set, never reset: nothing is called on them, so a thermal shutdown, a
     * disabled cooling unit or any other intervention does not survive, and neither does the physical
     * state the previous run reached. Replaying what happened is not what this does.
     *
     * <p>It can be asked for in any state, {@link State#READY} included, where it still rebuilds, and
     * after a restart that failed. The coordinator keeps its identity: the same instance ends up owning
     * a new set of sessions. Nothing is advanced, read or captured while rebuilding, so the first
     * {@link #step()} afterwards confirms tick {@code 1} again.
     *
     * <p>The candidate sessions are assembled and checked <b>before</b> anything of this coordinator is
     * touched. Only once both succeed is the whole set replaced, the global time put back to the
     * origin, both diagnoses cleared and the state left {@code READY}; that last part cannot fail. If
     * either the assembly or the check throws, the candidate is dropped, the site becomes
     * {@code FAILED}, the previous sessions stay as they were and are not used to advance again, and
     * the last confirmed global tick and {@link #lastFailure()} are left exactly as they were, same
     * instance included. What such a failure leaves is {@link #lastRestartFailure()}, and the original
     * exception propagates unwrapped: a failed restart is not a failed advance, so it never produces a
     * {@link DatacenterSiteCoordinationException}.
     *
     * <p><b>Not reentrant.</b> It cannot be called from inside a {@link #step()}, which is where an
     * observer runs: rebuilding there would replace the sessions a traversal is walking. Such a call is
     * rejected before anything is assembled, and the rejection travels out of the read like any other
     * failure of that read, so the attempt fails the way MS04c describes.
     *
     * @throws IllegalStateException if called while {@link #step()} is running
     * @throws DatacenterConfigValidationException if the site no longer assembles, which would mean the
     *         definition it was built from had changed underneath
     * @throws DatacenterBuildException if a room cannot be built or assembled
     * @throws RuntimeException propagated unwrapped from the assembly or from the checks
     */
    void restart() {
        if (advancing)
            throw new IllegalStateException("the site cannot be restarted while it is advancing");

        State previous = state;
        SimulationTick origin = new SimulationTick(0L, Duration.ZERO, timeStep);
        Map<RoomCode, RoomSimulationSession> candidate;
        try {
            candidate = sessionFactory.create(site, timeStep, seedPolicy);
        } catch (RuntimeException exception) {
            throw restartFailed(SiteRestartFailurePhase.ASSEMBLY, previous, exception);
        }
        try {
            requireConsistentAssembly(site, candidate, origin);
        } catch (RuntimeException exception) {
            throw restartFailed(SiteRestartFailurePhase.VERIFICATION, previous, exception);
        }

        // Nothing below can fail: the whole set is adopted at once and nothing of the old one is kept.
        sessions = candidate;
        lastCompletedTick = origin;
        lastFailure = null;
        lastRestartFailure = null;
        state = State.READY;
    }

    /**
     * Records a failed restart and hands back the original exception to throw.
     *
     * <p>It touches only what a failed restart owns: the state and the restart diagnosis. The sessions,
     * the last confirmed global tick and the diagnosis of a failed advance are left untouched, so a
     * site that was stopped by an advance keeps saying why.
     *
     * @param phase where the restart was
     * @param previous state the site was in when the restart was asked for
     * @param exception the original exception, of which only type and message are kept
     * @return {@code exception}, so the caller can throw it unwrapped
     */
    private RuntimeException restartFailed(
            SiteRestartFailurePhase phase,
            State previous,
            RuntimeException exception
    ) {
        state = State.FAILED;
        lastRestartFailure = new SiteRestartFailure(phase, previous, lastCompletedTick,
                exception.getClass(), Optional.ofNullable(exception.getMessage()));
        return exception;
    }

    /**
     * Returns what is known about the restart that failed, if one did.
     *
     * <p>Empty until a restart fails, and emptied again by one that succeeds. A second failed restart
     * replaces it and leaves {@link #lastFailure()} alone, so the two never overwrite each other: a
     * site can report both why its last advance stopped it and why it could not be rebuilt. A call
     * rejected because the site is {@code FAILED}, or because a restart was asked for mid-advance, is
     * not an attempt and changes neither.
     *
     * @return the diagnosis of the failed restart, or empty when none failed
     */
    Optional<SiteRestartFailure> lastRestartFailure() {
        return Optional.ofNullable(lastRestartFailure);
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
     * <p>The attempt follows the traversal as it happens: which room is being advanced, what was being
     * done to it, and how many rooms are already behind. A room joins the completed ones only after it
     * returned normally and both checks passed, so progress is never deduced afterwards by reading the
     * clocks again.
     *
     * @param target the tick every room is asked for
     * @param attempt tracking of this attempt, updated as the traversal advances
     *
     * @throws IllegalStateException if a room does not land on {@code target}
     * @throws RuntimeException propagated unchanged from a failing room
     */
    private void advanceRooms(SimulationTick target, StepAttempt attempt) {
        int index = 0;
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomCode code = entry.getKey();
            RoomSimulationSession session = entry.getValue();
            attempt.enteringRoom(index, code);
            SimulationTick produced = session.step();
            if (!target.equals(produced)) {
                attempt.disagreedOn(SiteStepFailurePhase.RETURNED_TICK_CHECK, target, produced);
                throw new IllegalStateException("room '" + code.value() + "' returned an unexpected tick:"
                        + " expected " + target + ", found " + produced);
            }
            SimulationTick observed = session.currentTick();
            if (!target.equals(observed)) {
                attempt.disagreedOn(SiteStepFailurePhase.ROOM_CLOCK_CHECK, target, observed);
                throw new IllegalStateException("room '" + code.value() + "' did not land on the requested"
                        + " tick: expected " + target + ", found " + observed);
            }
            attempt.roomCompleted();
            index++;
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
     * Returns what is known about the attempt that failed, if one did.
     *
     * <p>Empty while the site is {@link State#READY} or {@link State#ACTIVE}, because no attempt has
     * failed. Once one has, it holds the same immutable diagnosis the thrown
     * {@link DatacenterSiteCoordinationException} carries, and it keeps holding it: a later call
     * rejected because the site is {@code FAILED} is not another attempt and never replaces it.
     *
     * <p>Failures of <em>construction</em> never appear here. They keep their own types, messages and
     * causes, and produce no coordinator at all.
     *
     * @return the diagnosis of the failed attempt, or empty when none failed
     */
    Optional<SiteStepFailure> lastFailure() {
        return Optional.ofNullable(lastFailure);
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
     * {@link #requireRoomsAt(Map, SimulationTick, String, StepAttempt)}; only the phrase that explains
     * the disagreement differs.
     *
     * <p><b>It is static, and deliberately so.</b> Construction and {@link #restart()} both check a set
     * of sessions that the coordinator does not own yet, against the origin that set is supposed to
     * stand on. Taking both as arguments makes it impossible to consult the current map or the current
     * tick by accident, which during a restart would check the wrong thing entirely.
     *
     * @param site site the candidate must agree with
     * @param candidate sessions to check, in the order they were assembled
     * @param origin tick every candidate session must stand on
     *
     * @throws IllegalStateException if any of those invariants does not hold
     */
    private static void requireConsistentAssembly(
            DatacenterSiteDefinition site,
            Map<RoomCode, RoomSimulationSession> candidate,
            SimulationTick origin
    ) {
        List<RoomCode> declared = site.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList();
        List<RoomCode> assembled = roomCodesOf(candidate);
        if (!declared.equals(assembled))
            throw new IllegalStateException("assembled rooms do not match the site declaration: declared "
                    + codes(declared) + ", assembled " + codes(assembled));

        for (Map.Entry<RoomCode, RoomSimulationSession> entry : candidate.entrySet()) {
            RoomCode code = entry.getKey();
            RoomSimulationSession session = entry.getValue();
            if (!code.equals(session.roomCode()))
                throw new IllegalStateException("room '" + code.value() + "' holds the session of room '"
                        + session.roomCode().value() + "'");
        }
        requireRoomsAt(candidate, origin, "does not start at the initial tick", new StepAttempt());
    }

    /**
     * Requires every room to stand exactly on an expected tick.
     *
     * <p>The three components are compared at once, by {@link SimulationTick} equality: index, elapsed
     * time and delta, as exact values and never as seconds in {@code double}. A single disagreement
     * invalidates the whole check, so an attempt that would start from an inconsistent site never
     * advances a room.
     *
     * <p>The first room that disagrees is recorded on the attempt before the failure is thrown, which
     * is how a diagnosis later names it. Construction passes an attempt of its own and discards it: a
     * site that fails to build produces no coordinator, so nothing reads it.
     *
     * @param rooms sessions to check, which during a restart are the candidate ones
     * @param expected tick every room must stand on
     * @param disagreement phrase describing what the mismatch means, used in the failure message
     * @param attempt tracking to record the disagreement on
     *
     * @throws IllegalStateException if a room stands on a different tick
     */
    private static void requireRoomsAt(
            Map<RoomCode, RoomSimulationSession> rooms,
            SimulationTick expected,
            String disagreement,
            StepAttempt attempt
    ) {
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : rooms.entrySet()) {
            SimulationTick tick = entry.getValue().currentTick();
            if (expected.equals(tick)) continue;
            attempt.roomNotReady(entry.getKey(), expected, tick);
            throw new IllegalStateException("room '" + entry.getKey().value() + "' " + disagreement
                    + ": expected " + expected + ", found " + tick);
        }
    }

    /** Renders room codes for a failure message, without exposing anything they key. */
    private static String codes(List<RoomCode> rooms) {
        return rooms.stream().map(RoomCode::value).toList().toString();
    }

    /**
     * Where one attempt got to, tracked as it happens.
     *
     * <p>One instance belongs to one attempt and is read only if that attempt fails. It follows the
     * <b>point of execution</b>, which is what decides the phase: nothing is inferred from the text or
     * the type of what was thrown. A successful tick costs it four field writes per room and allocates
     * no list, because the progress is kept as a count and turned into lists only when diagnosing.
     *
     * <p>It holds no session, model, clock or exception: a room code and ticks, all immutable.
     */
    private static final class StepAttempt {

        private SiteStepFailurePhase phase = SiteStepFailurePhase.TARGET_PREPARATION;
        private SimulationTick target;
        private RoomCode room;
        private SimulationTick expected;
        private SimulationTick observed;
        private int completed;

        /** Records the computed target and moves on to checking that the rooms are ready for it. */
        SimulationTick targetComputed(SimulationTick computed) {
            this.target = computed;
            this.phase = SiteStepFailurePhase.ROOM_READINESS_CHECK;
            return computed;
        }

        /** Records the room that is not standing on the tick the attempt starts from. */
        void roomNotReady(RoomCode code, SimulationTick required, SimulationTick found) {
            this.room = code;
            this.expected = required;
            this.observed = found;
        }

        /** Records that this room is now being advanced, with {@code index} rooms already completed. */
        void enteringRoom(int index, RoomCode code) {
            this.phase = SiteStepFailurePhase.ROOM_EXECUTION;
            this.completed = index;
            this.room = code;
        }

        /** Records which of the two checks after a room's step disagreed, and with what. */
        void disagreedOn(SiteStepFailurePhase check, SimulationTick required, SimulationTick found) {
            this.phase = check;
            this.expected = required;
            this.observed = found;
        }

        /** Records that the room just verified completed; it stops being the room of this attempt. */
        void roomCompleted() {
            this.completed++;
            this.room = null;
        }

        /**
         * Turns the tracking into the immutable diagnosis of this attempt.
         *
         * <p>The room lists are sliced from the declared order by the count of completed rooms, never
         * by reading the clocks again, which after a failure would describe a site that has already
         * moved. In the two phases where no room ran, every room is pending; in the room-scoped ones
         * the failing room belongs to neither list. The arithmetic that failed is not repeated: the
         * target is reported only if it had been computed.
         *
         * @param lastCompletedTick last confirmed global tick, left untouched by the failure
         * @param declared room codes in declaration order
         * @param cause the original exception, of which only type and message are kept
         * @return the diagnosis
         */
        SiteStepFailure diagnose(SimulationTick lastCompletedTick, List<RoomCode> declared,
                RuntimeException cause) {
            boolean roomScoped = phase != SiteStepFailurePhase.TARGET_PREPARATION
                    && phase != SiteStepFailurePhase.ROOM_READINESS_CHECK;
            List<RoomCode> completedRooms = roomScoped ? declared.subList(0, completed) : List.of();
            List<RoomCode> pendingRooms = roomScoped
                    ? declared.subList(completed + 1, declared.size())
                    : declared;
            return new SiteStepFailure(phase, lastCompletedTick,
                    Optional.ofNullable(target), Optional.ofNullable(room),
                    completedRooms, pendingRooms,
                    Optional.ofNullable(expected), Optional.ofNullable(observed),
                    cause.getClass(), Optional.ofNullable(cause.getMessage()));
        }
    }
}

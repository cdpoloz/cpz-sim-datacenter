package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.system.CoolingSystem;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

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
 * standing still: nothing is advanced, no sample is read, no capture is taken and the site's own
 * history is open and empty.
 * From there, {@link #step()} advances the whole site exactly one tick, and it is the only way the site
 * moves. {@link #restart()} takes it back to that origin by <b>rebuilding</b> every session from the
 * original definition, the step and the policy, which are kept as received: no file is read again, no
 * seed changes, and the previous sessions are dropped rather than reset.
 *
 * <p><b>Sequential and single-threaded.</b> One {@code step()} visits the rooms one after another, in
 * declaration order, on the calling thread. There is no parallelism, no speculative execution and no
 * second engine, and an instance must be used from a single thread: nothing here is synchronized.
 * Atomicity below is <em>logical</em>, not thread-safety: it is about what a reader of this object can
 * observe between two of its own calls, and no guarantee is made across threads.
 *
 * <h2>What one advance publishes</h2>
 * <p>A confirmed tick does not travel alone. Every advance that completes also publishes the snapshot
 * of that very step, {@link DatacenterSiteSnapshot}, holding one capture per room and the operational
 * aggregate of the site, and the two are kept as a <b>single immutable pair</b>: the confirmed tick and
 * its snapshot are written once, together, and are read together through {@link #lastCompletedTick()}
 * and {@link #lastSnapshot()}. There is no window in which the tick has moved and the snapshot has not,
 * nor the other way round.
 *
 * <p>While an advance is being prepared — the rooms advancing, the captures being taken, the candidate
 * being built and validated — a reader still sees the <em>previous</em> pair, whichever it was, and the
 * previous state. Nothing partial is ever published: either the whole new pair replaces the whole old
 * one, or neither moves. Reading is pure: {@link #lastSnapshot()} hands back what was published and
 * builds, captures, aggregates and advances nothing, so consulting a site never costs it a sample.
 *
 * <p>{@link #lastSnapshot()} retains only the last publication, and that has not changed. What has is
 * that the site now keeps a history of its own beside it, bounded by a {@link SiteHistoryPolicy} and
 * read through {@link #history()}: whole publications for the recent ticks and reduced points - site,
 * rooms and aisles - for far longer. The history is <b>owned</b>, not shared: nothing outside this
 * object records into it, and a successful {@link #restart()} replaces it with an empty one belonging
 * to a new run. A caller may still keep the values {@link #lastSnapshot()} hands it, which go on
 * describing their own step however far the site runs afterwards, and survive a {@link #restart()}.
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
 * traversal, followed by a complete, verified capture of every room, confirms it.
 *
 * <p>The origin publishes no snapshot: {@link #lastSnapshot()} is empty there, and it is empty again
 * after a successful {@link #restart()}. A snapshot of tick {@code 0} is never produced, because no
 * step ran to be described.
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
 * no retry and no compensation. What is protected is the <em>published</em> pair, time and snapshot,
 * which stays exactly as the last complete advance left it, same instances included — a failure after
 * every room moved does not degrade it, replace it or empty it. A desynchronized site is not repaired
 * room by room either: {@link #restart()} replaces every session at once, which is a new run from the
 * origin, not a recovery of the one that failed.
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
 * <p>The observable guarantee is the state, the confirmed tick, the published snapshot of that tick,
 * the two diagnoses and the history of the current run, and nothing else. Recovering one room on its
 * own, targeted operations and replay are not part of it, and neither is any history of a run that a
 * restart has already replaced. This class stays internal to the package.
 *
 * @author CPZ
 */
final class DatacenterSiteCoordinator implements AutoCloseable {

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
     * The configuration this site was <b>given</b>, kept whole and untouched. When a replay plan
     * substitutes a mode, this is still the declaration: it is what the run configuration records,
     * and the only thing that can answer what the site was asked to be. Nothing is ever rebuilt
     * from the effective modes to recover it.
     */
    private final DatacenterSiteDefinition declaredSite;

    /**
     * The three arguments the site was built from, kept verbatim so {@link #restart()} can rebuild
     * every session from them alone, without reading any file again. They are the whole basis of a
     * rebuild: no seed, override, configuration or duration ever changes.
     *
     * <p>This is the <b>effective</b> declaration: the one the plan produced, which is what the
     * rooms, the snapshots, the identity and the archived units are built from, so advancing and
     * restarting keep the composition the run actually has.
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
     * How this run is driven, when it is driven by recorded observations at all, or {@code null}
     * for a site that generates everything. Fixed for the object: a restart replays the same plan.
     */
    private final SiteDatasetPlan plan;

    /**
     * The observations of the plan, read from disk <b>once</b> and kept as values. A restart
     * rebuilds every session from these and never opens a workbook again, so the files may be
     * moved or deleted after the site exists. {@code null} when there is no plan.
     */
    private final SiteDatasetImport datasets;

    /**
     * The coverage check bound to the <em>current</em> sessions, because it reads the servers those
     * sessions installed. Replaced as a whole by a successful restart, like the sessions it
     * belongs to. {@code null} when there is no plan.
     */
    private SiteDatasetCoverage coverage;

    /**
     * Watches the capture and the assembly of a step, which no source read can reach; it holds nothing
     * and is {@link SitePublicationObserver#NONE} unless a caller inside the package supplied one.
     */
    private final SitePublicationObserver publicationObserver;

    /**
     * Watches the execution phase of a targeted operation, which no source read and no publication
     * stage reaches; it holds nothing and is {@link SiteOperationObserver#NONE} unless a caller
     * inside the package supplied one.
     */
    private final SiteOperationObserver operationObserver;

    /** How much of its own past the site keeps; fixed for the object and carried across restarts. */
    private final SiteHistoryPolicy historyPolicy;

    /** Whether, and where, the site writes a durable copy; fixed for the object. */
    private final SiteArchivePolicy archivePolicy;

    /**
     * The owned sessions, in declaration order and keyed by room code; never exposed. Replaced as a
     * whole by a successful restart, and never mutated entry by entry.
     */
    private Map<RoomCode, RoomSimulationSession> sessions;

    /**
     * The history of the current run, owned outright: nothing else records into it, clears it or
     * replaces it, and {@link #history()} hands out a reading view rather than the store itself.
     * Replaced as a whole, with a new run identity, by a successful restart.
     */
    private SiteHistoryStore history;

    /** The names of the current run, shared by its history and its archive. */
    private SiteSeriesIdentity identity;

    /**
     * The durable half of the current run, owned outright: one background thread and one bounded
     * queue, or nothing at all when the archive is off. Replaced as a whole, after the previous
     * one has been drained, by a successful restart.
     */
    private SiteDurableArchive archive;

    /** Set by {@link #close()}, which is not a state of the site and adds none. */
    private boolean closed;

    /**
     * The confirmed tick and the snapshot of that very step, as one value.
     *
     * <p>Holding them in a single immutable pair is what makes a confirmation atomic in the only sense
     * this class promises: one reference write publishes both, so no reader can catch a moved tick next
     * to a stale snapshot. A candidate pair is built and verified in full before this field is touched,
     * and replacing it is the last thing an advance does.
     */
    private Publication published;

    /** Mutable because an advance moves them and a restart resets them; none of them has a setter. */
    private State state;
    private SiteStepFailure lastFailure;
    private SiteRestartFailure lastRestartFailure;
    private SiteOperationFailure lastOperationFailure;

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
     * Set while {@link #restart()} is running, so that a reentrant {@link #step()} or
     * {@link #restart()} can be rejected.
     *
     * <p>{@link #advancing} does not cover a rebuild, and a rebuild calls out too: the
     * {@link SitePublicationObserver} runs between its stages, with the candidate half-prepared and
     * the old sessions still in place. Anything started from there would work on a site that is about
     * to be replaced. A nested advance would move the rooms the rebuild is about to drop and publish a
     * tick the site never really reached; a nested rebuild would replace the sessions and the
     * publication the outer rebuild is still deciding about, and on its way out would clear this very
     * flag and leave the outer one unprotected. Either way the outer rebuild could then fail and leave
     * behind a published pair that no completed advance ever produced.
     *
     * <p>Like {@link #advancing} it is not a state of the site, nothing outside this class can see it,
     * and it is not a lock: a coordinator is used from a single thread. Only the outermost rebuild
     * clears it, in its {@code finally}, because a rejected call never sets it. Queries stay available
     * throughout, and they keep answering with the publication the rebuild has not replaced yet.
     */
    private boolean restarting;

    /**
     * Set while the execution phase of a targeted operation is running, so that a reentrant
     * {@link #step()}, {@link #restart()} or operation can be rejected.
     *
     * <p>An operation calls out exactly once, from inside {@link #execute}: a
     * {@link SiteOperationObserver} runs on both edges of the change, with the entity about to be
     * written or just written. Nothing may be started from there. A nested advance would move the
     * rooms in the middle of a change and publish a tick taken over a half-written entity; a nested
     * rebuild would drop the very session the change is being made in; a nested operation would
     * write a second entity from inside the execution phase of the first, so that a failure could
     * no longer say which change was under way.
     *
     * <p>Like the other two it is not a state of the site, nothing outside this class can see it,
     * and it is not a lock. Only the outermost operation clears it, in its {@code finally}, because
     * a rejected call never sets it. Validation sets nothing: it calls nothing that could come back.
     */
    private boolean operating;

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
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(), SitePublicationObserver.NONE,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled(), SiteOperationObserver.NONE, null);
    }

    /**
     * A site that keeps as much of its own past as the given policy allows.
     *
     * @param site          the rooms to assemble
     * @param timeStep      the step every room advances with
     * @param seedPolicy    the seeds every room is built from
     * @param historyPolicy how many full and reduced ticks to keep
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteHistoryPolicy historyPolicy
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(),
                SitePublicationObserver.NONE, historyPolicy, SiteArchivePolicy.disabled(),
                SiteOperationObserver.NONE, null);
    }

    /**
     * A site that keeps its own past and writes a durable copy of it.
     *
     * @param site          the rooms to assemble
     * @param timeStep      the step every room advances with
     * @param seedPolicy    the seeds every room is built from
     * @param historyPolicy how many full and reduced ticks to keep in memory
     * @param archivePolicy whether, and where, to write a durable copy
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteHistoryPolicy historyPolicy,
            SiteArchivePolicy archivePolicy
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(),
                SitePublicationObserver.NONE, historyPolicy, archivePolicy, SiteOperationObserver.NONE, null);
    }

    /**
     * A site with a publication observer, a history policy and an archive policy of its own.
     *
     * @param site                the rooms to assemble
     * @param timeStep            the step every room advances with
     * @param seedPolicy          the seeds every room is built from
     * @param publicationObserver the internal seam used to exercise failures
     * @param historyPolicy       how many full and reduced ticks to keep in memory
     * @param archivePolicy       whether, and where, to write a durable copy
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SitePublicationObserver publicationObserver,
            SiteHistoryPolicy historyPolicy,
            SiteArchivePolicy archivePolicy
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(), publicationObserver,
                historyPolicy, archivePolicy, SiteOperationObserver.NONE, null);
    }

    /**
     * A site with a publication observer and a history policy of its own.
     *
     * @param site                the rooms to assemble
     * @param timeStep            the step every room advances with
     * @param seedPolicy          the seeds every room is built from
     * @param publicationObserver the internal seam used to exercise failures
     * @param historyPolicy       how many full and reduced ticks to keep
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SitePublicationObserver publicationObserver,
            SiteHistoryPolicy historyPolicy
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(), publicationObserver,
                historyPolicy, SiteArchivePolicy.disabled(), SiteOperationObserver.NONE, null);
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
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(workloadReadObserver),
                SitePublicationObserver.NONE, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled(), SiteOperationObserver.NONE, null);
    }

    /**
     * Assembles a site whose publication stages are reported to an observer.
     *
     * <p>Same construction as the three-argument form in every other respect. The observer learns, by
     * value, which room is about to be captured and when the candidate is about to be assembled, which
     * is how code inside the package can watch, or interrupt, the two stages that no source read
     * reaches; see {@link SitePublicationObserver}.
     *
     * @param site site to own, validated as a whole by the assembly stage
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param publicationObserver observer notified before each capture and before the assembly
     *
     * @throws NullPointerException if any argument is {@code null}
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SitePublicationObserver publicationObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(), publicationObserver,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled(), SiteOperationObserver.NONE, null);
    }

    /**
     * Assembles a site that reports both its workload reads and its publication stages.
     *
     * <p>The two observers are independent and watch different moments of the same attempt: one the
     * execution of the rooms, the other what happens once every room has advanced.
     *
     * @param site site to own, validated as a whole by the assembly stage
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param workloadReadObserver observer notified on every effective workload read
     * @param publicationObserver observer notified before each capture and before the assembly
     *
     * @throws NullPointerException if any argument is {@code null}
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            WorkloadReadObserver workloadReadObserver,
            SitePublicationObserver publicationObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(workloadReadObserver),
                publicationObserver, SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled(),
                SiteOperationObserver.NONE, null);
    }

    /**
     * Assembles a site whose targeted operations are reported to an observer.
     *
     * <p>Same construction as the three-argument form in every other respect. The observer learns,
     * by value, which order is being carried out in which room, on both edges of the change, which
     * is how code inside the package can watch, or interrupt, the one phase that no source read and
     * no publication stage reaches; see {@link SiteOperationObserver}.
     *
     * @param site site to own, validated as a whole by the assembly stage
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param operationObserver observer notified on both edges of every targeted change
     *
     * @throws NullPointerException if any argument is {@code null}
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteOperationObserver operationObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(),
                SitePublicationObserver.NONE, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled(), operationObserver, null);
    }

    /**
     * A site that keeps its own past, writes a durable copy of it and reports its operations.
     *
     * @param site              the rooms to assemble
     * @param timeStep          the step every room advances with
     * @param seedPolicy        the seeds every room is built from
     * @param historyPolicy     how many full and reduced ticks to keep in memory
     * @param archivePolicy     whether, and where, to write a durable copy
     * @param operationObserver observer notified on both edges of every targeted change
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteHistoryPolicy historyPolicy,
            SiteArchivePolicy archivePolicy,
            SiteOperationObserver operationObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(),
                SitePublicationObserver.NONE, historyPolicy, archivePolicy, operationObserver, null);
    }

    /**
     * Assembles a site whose run replays recorded observations.
     *
     * <p>The plan says, room by room, where that room's server inputs come from and under which
     * effective mode, and it says the one grid every room is asked for. Preparing a site like this
     * does, in order and <b>before</b> this object exists: it builds the effective declaration from
     * the plan, builds the models once, reads and checks every workbook the plan names, assembles
     * the sessions over those same models, and finally requires the observations to reach every
     * point of the grid. Any of those failing throws and produces no coordinator, which is what
     * "an invalid preparation cannot start" means here.
     *
     * <p>Once it returns, nothing is read from disk again. The observations are values, so the
     * workbooks may be moved or deleted and a {@link #restart()} still rebuilds the same run from
     * memory.
     *
     * <p>Everything else is the three-argument form: the same states, the same confirmed tick, the
     * same publication, the same history and the same archive. A run with a plan is not a
     * different kind of site, and rooms the plan drives synthetically behave exactly as they would
     * with no plan at all.
     *
     * @param site site to own, whose rooms the plan must name exactly
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param plan how this run is driven
     *
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if the plan and the site disagree, or if a room's effective
     *         mode is incompatible with what that room declares
     * @throws SiteDatasetImportException if a workbook cannot be read, does not match its declared
     *         link, breaks a dataset rule or lacks the metric its mode replays
     * @throws SiteDatasetAvailabilityException if the observations do not reach every point
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetPlan plan
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(),
                SitePublicationObserver.NONE, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled(), SiteOperationObserver.NONE,
                Objects.requireNonNull(plan, "plan cannot be null"));
    }

    /**
     * Assembles a replaying site whose workload reads are reported to an observer.
     *
     * <p>Same preparation as the four-argument form. The observer learns, by value, which room
     * read at which tick, which is how code inside the package can watch a traversal or make a
     * room fail in a controlled way; it neither supplies nor replaces a source, recorded or
     * generated.
     *
     * @param site site to own, whose rooms the plan must name exactly
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param plan how this run is driven
     * @param workloadReadObserver observer notified on every effective workload read
     *
     * @throws NullPointerException if any argument is {@code null}
     * @see #DatacenterSiteCoordinator(DatacenterSiteDefinition, Duration, RoomSeedPolicy, SiteDatasetPlan)
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetPlan plan,
            WorkloadReadObserver workloadReadObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(workloadReadObserver),
                SitePublicationObserver.NONE, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled(), SiteOperationObserver.NONE,
                Objects.requireNonNull(plan, "plan cannot be null"));
    }

    /**
     * A replaying site that keeps its own past, writes a durable copy of it and reports both its
     * publication stages and its targeted operations.
     *
     * @param site              the rooms to assemble
     * @param timeStep          the step every room advances with
     * @param seedPolicy        the seeds every room is built from
     * @param plan              how this run is driven
     * @param historyPolicy     how many full and reduced ticks to keep in memory
     * @param archivePolicy     whether, and where, to write a durable copy
     * @param publicationObserver observer notified before each capture and before the assembly
     * @param operationObserver observer notified on both edges of every targeted change
     */
    DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetPlan plan,
            SiteHistoryPolicy historyPolicy,
            SiteArchivePolicy archivePolicy,
            SitePublicationObserver publicationObserver,
            SiteOperationObserver operationObserver
    ) {
        this(site, timeStep, seedPolicy, new DatacenterSiteSessionFactory(), publicationObserver,
                historyPolicy, archivePolicy, operationObserver,
                Objects.requireNonNull(plan, "plan cannot be null"));
    }

    /**
     * Assembles the site with a given assembly stage and fixes the origin of its logical time.
     *
     * <p>The one place where the sessions are built, the arguments are kept and the site is checked,
     * shared by every other form. Nothing is published until it returns: no reference to this
     * coordinator escapes, and the state becomes {@code READY} only after the checks pass.
     */
    private DatacenterSiteCoordinator(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            DatacenterSiteSessionFactory sessionFactory,
            SitePublicationObserver publicationObserver,
            SiteHistoryPolicy historyPolicy,
            SiteArchivePolicy archivePolicy,
            SiteOperationObserver operationObserver,
            SiteDatasetPlan plan
    ) {
        // Checked here, and in this order, because the stages below are no longer the first thing
        // that looks at these three: the assembly stage used to be, and a null argument has to keep
        // reporting what it always reported.
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        Objects.requireNonNull(publicationObserver, "publicationObserver cannot be null");
        Objects.requireNonNull(operationObserver, "operationObserver cannot be null");
        Objects.requireNonNull(historyPolicy, "historyPolicy cannot be null");
        Objects.requireNonNull(archivePolicy, "archivePolicy cannot be null");
        // The declaration the run actually assembles: with a plan, the same rooms carrying their
        // effective modes. The argument is never modified, and from here on this is the site.
        if (plan != null && !plan.step().equals(timeStep))
            throw new IllegalArgumentException("the run's grid advances by " + plan.step()
                    + " and its rooms advance by " + timeStep + "; a site has one common step");
        DatacenterSiteDefinition effective = plan == null ? site : plan.effectiveSite(site);
        // The models are built once and handed to both halves of the preparation, so the
        // installation the observations were checked against is the one the rooms will advance.
        Map<RoomCode, Datacenter> models = new DatacenterSiteFactory().create(effective);
        SiteDatasetImport imported = plan == null ? null
                : new SiteDatasetImporter().importAll(plan, effective, models);
        Map<RoomCode, RoomSimulationSession> assembled =
                sessionFactory.create(effective, timeStep, seedPolicy, imported, models);
        SimulationTick origin = new SimulationTick(0L, Duration.ZERO, timeStep);
        requireConsistentAssembly(effective, assembled, origin);
        // The whole interval, before a single session is published as this object's own. A run
        // whose data cannot reach every point it names produces no coordinator at all.
        SiteDatasetCoverage prepared = imported == null ? null
                : SiteDatasetCoverage.of(imported, models);
        if (prepared != null) prepared.requireAll();
        this.publicationObserver = publicationObserver;
        this.operationObserver = operationObserver;
        this.historyPolicy = historyPolicy;
        this.archivePolicy = archivePolicy;
        this.sessions = assembled;
        this.declaredSite = site;
        this.site = effective;
        this.timeStep = timeStep;
        this.seedPolicy = seedPolicy;
        this.sessionFactory = sessionFactory;
        this.plan = plan;
        this.datasets = imported;
        this.coverage = prepared;
        this.published = Publication.atOrigin(origin);
        this.identity = SiteSeriesIdentity.of(effective, timeStep);
        this.history = new SiteHistoryStore(identity, historyPolicy);
        this.archive = openArchive(identity);
        this.state = State.READY;
    }

    private SiteDurableArchive openArchive(SiteSeriesIdentity names) {
        return new SiteDurableArchive(
                new SiteArchiveWriter(declaredSite, site, names, seedPolicy, archivePolicy,
                        datasets),
                SiteDurableArchive.DEFAULT_QUEUE_CAPACITY);
    }

    /**
     * The history of this site, as much of it as the policy keeps.
     *
     * <p>What comes back is a <b>reading</b> view. The store itself never leaves this object: the
     * coordinator is the only thing that records into it, the only thing that clears it and the only
     * thing that replaces it on a restart. A caller may read the series at any level and in any state,
     * including while the site has failed, and reading changes nothing.
     *
     * <p>The view is bound to the <b>current</b> run. A successful {@link #restart()} opens a new run
     * with an empty history and a new identity, and a view taken before it goes on describing the run
     * it was taken from, which by then is no longer the one the site is advancing.
     *
     * @return the history of the current run
     */
    SiteHistoryView history() {
        return history;
    }

    /**
     * @return whether this site writes a durable copy of its history at all
     */
    boolean archiveEnabled() {
        return archive.enabled();
    }

    /**
     * The failure the background writer stopped at, if it has.
     *
     * <p>Reading it changes nothing and may be done at any time. The site observes it by itself at
     * three barriers - before an advance, on a close and on a restart - so a caller that never
     * reads it still cannot run on past a disk that is not being written.
     *
     * @return the failure, empty while the archive is healthy or off
     */
    Optional<SiteArchiveFailure> lastArchiveFailure() {
        return archive.failure();
    }

    /**
     * What the durable archive noticed and did not stop for.
     *
     * <p>A bounded, newest-last window of the warnings the writer produced: a destination running
     * out of room, free space that could not be read, a directory entry that could not be
     * synchronised. Reading it changes nothing. It is bounded on purpose, so a run that warns on
     * every tick cannot grow a list for ever; {@link #droppedArchiveWarningCount()} says how many
     * older ones were let go.
     *
     * @return the warnings still held, oldest first
     */
    List<SiteArchiveWarning> archiveWarnings() {
        return archive.warnings();
    }

    /**
     * @return how many warnings were dropped to keep the window bounded
     */
    long droppedArchiveWarningCount() {
        return archive.droppedWarningCount();
    }

    /**
     * How far the <b>disk</b> has got, which is not how far the site has got.
     *
     * @return the newest tick certainly on disk for every room, 0 when none is or the archive is
     *         off. It is never ahead of {@link #lastCompletedTick()} and usually behind it,
     *         because a period is only on disk once it has ended.
     */
    long lastDurableTickIndex() {
        return archive.lastDurableTickIndex();
    }

    /**
     * @return how many confirmed publications are waiting to be written or being written
     */
    int pendingArchiveCount() {
        return archive.pendingCount();
    }

    /**
     * Lets the background writer try again, from the publication it stopped on.
     *
     * <p>Nothing is dropped and nothing is skipped: the queue is exactly as the failure left it.
     * A unit that is already on disk is recognised and not written twice.
     *
     * @return whether there was a failure to retry
     */
    boolean retryArchive() {
        return archive.retry();
    }

    /**
     * Waits until everything confirmed so far is on its way to disk, without closing anything.
     *
     * @throws SiteArchiveException if the writer failed while draining
     */
    void drainArchive() {
        archive.drain();
    }

    /**
     * Closes the site: drains the durable archive, publishes its partial period, stops its thread
     * and lets go of its resources.
     *
     * <p>Idempotent. It is <b>not</b> a state of the site - there are three states and closing
     * adds none - but a closed site refuses to advance and to restart, because neither could be
     * made durable any more. A failure that was never resolved stops the partial period from
     * being published: nothing is emptied before somebody has decided what to do about what could
     * not be written, and the queue is left for them to look at.
     *
     * @throws SiteArchiveException if something could not be made durable
     */
    @Override
    public void close() {
        closed = true;
        // The archive's own close is idempotent: it drains and stops once, and from then on it
        // only repeats what is still unresolved. Short-circuiting here instead would make the
        // second call silent about a failure the first one reported.
        archive.close();
    }

    /**
     * @return whether {@link #close()} has been called
     */
    boolean isClosed() {
        return closed;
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
     * <p>It is one half of the published pair, and {@link #lastSnapshot()} is the other: both are read
     * from the same immutable value, so a tick of index {@code n} is always accompanied by the snapshot
     * of {@code n}, or — only at the origin and after a restart — by no snapshot at all.
     *
     * @return the last completed global tick, never {@code null}
     */
    SimulationTick lastCompletedTick() {
        return published.tick();
    }

    /**
     * Returns the snapshot of the last global advance that completed, if one did.
     *
     * <p>Empty at the origin of a site and empty again after a successful {@link #restart()}, because
     * no step has been taken: a snapshot of tick {@code 0} does not exist. Once an advance confirms, it
     * holds the snapshot of exactly that tick, the one built and validated before the tick was
     * confirmed, and it keeps holding it until the next advance confirms another.
     *
     * <p><b>A pure query.</b> It captures nothing, builds nothing, aggregates nothing and advances
     * nothing: it hands back a value that already exists. Calling it any number of times reads no input
     * sample, consumes no random generator, records nothing and leaves the rooms exactly where they
     * were — including while the site is {@code FAILED}, where it keeps returning the same instance the
     * last complete advance published.
     *
     * <p>What it hands back retains no live state: a {@link DatacenterSiteSnapshot} is a set of
     * immutable values, so holding one neither pins a session nor lets anything reach a model, an
     * engine, a source or the map of sessions. Keeping the snapshots of earlier steps is the caller's
     * own business; this coordinator retains only the last one.
     *
     * @return the snapshot of the last confirmed global tick, or empty when none has been confirmed
     */
    Optional<DatacenterSiteSnapshot> lastSnapshot() {
        return Optional.ofNullable(published.snapshot());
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
    /**
     * How this run is driven, when it replays recorded observations.
     *
     * @return the plan of this run, or empty for a site that generates everything
     */
    Optional<SiteDatasetPlan> plan() {
        return Optional.ofNullable(plan);
    }

    /**
     * The observations this run was prepared from, read once and kept as values.
     *
     * @return the imported datasets, or empty for a site that generates everything
     */
    Optional<SiteDatasetImport> datasets() {
        return Optional.ofNullable(datasets);
    }

    /**
     * Whether this run has confirmed every point its plan names.
     *
     * <p>Reading it changes nothing and it may be asked as often as one likes: once a plan is
     * finished the answer stays {@code true} until a {@link #restart()} opens a new run. A site
     * with no plan is never finished, because nothing bounds how far it may be advanced.
     *
     * @return {@code true} when the plan is complete and {@link #step()} would refuse
     */
    boolean planCompleted() {
        return plan != null && published.tick().index() >= plan.points();
    }

    /**
     * What one server was observed to be, given and made of, at one confirmed tick.
     *
     * <p>Derived on demand from two things this site already holds: the observations it imported,
     * which never change, and the snapshot that tick published, which is the only record of what
     * the simulation made of them. Nothing is stored for it and no series is duplicated anywhere.
     *
     * <p>Empty, rather than invented, whenever there is nothing to answer with:
     * <ul>
     *   <li>the run replays nothing, or replays other rooms than this one;</li>
     *   <li>the tick was never confirmed - including a tick an attempt failed on, whose results
     *       were never published and never will be;</li>
     *   <li>the tick is confirmed but its whole snapshot has already left the history's full
     *       window, which is what bounds how far back a trace can reach;</li>
     *   <li>that room does not install that server.</li>
     * </ul>
     *
     * <p>Reading is pure: it advances nothing, consumes no observation and changes no window.
     *
     * @param room the room to look in
     * @param server the installed server, by its local identity
     * @param tickIndex the confirmed tick to look at
     * @return what that server was given and produced, or empty
     *
     * @throws NullPointerException if {@code room} or {@code server} is {@code null}
     */
    Optional<SiteDatasetTrace> trace(RoomCode room, ServerLocation server, long tickIndex) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
        if (datasets == null || tickIndex < 1) return Optional.empty();
        Optional<RoomDatasetImport> observations = datasets.of(room);
        if (observations.isEmpty()) return Optional.empty();
        if (tickIndex > datasets.plan().points()) return Optional.empty();
        Optional<DatacenterSiteSnapshot> published = history.findSnapshot(tickIndex);
        if (published.isEmpty()) return Optional.empty();
        Optional<DatacenterSimulationStepSnapshot> captured = published.orElseThrow().findRoom(room);
        if (captured.isEmpty()) return Optional.empty();
        Optional<ServerEnergySnapshot> result = captured.orElseThrow().energySnapshot().servers()
                .stream()
                .filter(entry -> server.equals(new ServerLocation(entry.column(), entry.rackCode(),
                        entry.slot())))
                .findFirst();
        if (result.isEmpty()) return Optional.empty();

        RoomDatasetImport source = observations.orElseThrow();
        java.time.Instant requested = datasets.plan().queryAt((int) tickIndex);
        com.cpz.sim.datacenter.dataset.DatasetRow observation =
                source.replay().observationAt(server, requested);
        // Eligible is not the same as taken: an offline server keeps its observation and consumes
        // nothing, which is exactly the distinction this absence carries.
        boolean consumed = result.orElseThrow().status() != HardwareStatus.OFFLINE;
        Double value = observation.number(source.authoritativeMetric());
        return Optional.of(new SiteDatasetTrace(room, server, tickIndex, requested,
                java.time.Instant.parse(observation.text("timestampUtc")),
                source.authoritativeMetric(), observation,
                consumed && value != null ? OptionalDouble.of(value) : OptionalDouble.empty(),
                result.orElseThrow().status(), result.orElseThrow().utilization(),
                result.orElseThrow().currentPowerWatts()));
    }

    /**
     * The configuration this site was given, whole and unmodified.
     *
     * <p>A replay plan may have substituted the mode of a room; this still carries the mode that
     * room declares. What the rooms actually ran with is {@link #effectiveMode(RoomCode)}, and the
     * two are recorded separately in the run configuration for the same reason.
     *
     * @return the declaration, never the effective copy
     */
    DatacenterSiteDefinition declaredSite() {
        return declaredSite;
    }

    /**
     * The mode one room is actually advancing with.
     *
     * @param room the room to read
     * @return its effective mode, or empty when the site does not declare that room
     *
     * @throws NullPointerException if {@code room} is {@code null}
     */
    Optional<DatacenterDataInputMode> effectiveMode(RoomCode room) {
        Objects.requireNonNull(room, "room cannot be null");
        return site.findRoom(room).map(scoped -> scoped.definition().dataInputMode());
    }

    List<RoomCode> roomCodes() {
        return roomCodesOf(sessions);
    }

    /** Returns the codes of a set of sessions, in its own order, as an immutable list. */
    private static List<RoomCode> roomCodesOf(Map<RoomCode, RoomSimulationSession> rooms) {
        return List.copyOf(rooms.keySet());
    }

    /**
     * Puts a SUPPLY or EXHAUST unit of one room into or out of service, between two ticks.
     *
     * <p>The order is <b>explicit</b>: it says what the state of the unit must become, and it is
     * never a toggle. Asking twice for the same state asks for the same thing twice, which is why a
     * caller never has to read a state before giving an order, and why two opposite orders before
     * the same tick simply leave the last one standing. Nothing of the controller is handed out:
     * there is no toggle, no reset and no way to reach the cooling system through this path.
     *
     * <p>Both halves of the identity are required. The room is named by its {@link RoomCode}, even
     * when the site owns one room, and the unit by its <b>local</b> code, which only means something
     * inside that room: {@code SUPPLY-C01-C02} is declared by both rooms of the example site and is
     * two different units, so the same call differs only by the room it names. A code one room
     * declares and another does not is refused in the second, however valid it is in the first.
     *
     * <h2>When it takes effect</h2>
     * <p>Immediately and synchronously, on the owning thread, on the real controller the room's
     * thermal route consumes — the coupled room system or the conventional coordination stage,
     * whichever that room was built with. Nothing is queued and nothing is deferred, so the next
     * order sees the state this one left. What the order does <b>not</b> do is advance the site:
     * no tick moves, no source is read, no stage runs, no capture is taken and no publication is
     * replaced, so the change becomes visible only in the next tick that is confirmed. An order
     * given at the origin creates no snapshot of tick {@code 0}, and an order given on an
     * {@code ACTIVE} site leaves the last published pair exactly as it was until the next
     * {@link #step()} confirms another.
     *
     * <p>The thermal demand of the room stays with the existing controller: this changes which
     * units are in service and nothing else — not the air, not the rated capacity, not the
     * electrical calculation and not the temperature of anything.
     *
     * @param room the room that declares the unit, required
     * @param unitCode the local code of a SUPPLY or EXHAUST unit of that room, required
     * @param enabled {@code true} to put the unit into service, {@code false} to take it out
     *
     * @throws SiteOperationRejectedException if the site is failed, closed, advancing or being
     *         restarted, if either identity is missing, if the site declares no such room, if the
     *         room declares no such unit, or if the code names a unit of the other cooling family.
     *         Nothing is touched: the site keeps its state, its confirmed tick, its publication and
     *         its history, and goes on accepting work
     * @throws DatacenterSiteOperationException if the change itself fails once it has begun, which
     *         leaves the site {@code FAILED} and requiring a restart
     */
    void setRoomCoolingUnitEnabled(RoomCode room, String unitCode, boolean enabled) {
        SiteOperationRequest request = SiteOperationRequest.ofUnit(enabled
                ? SiteOperationKind.ROOM_COOLING_ENABLE
                : SiteOperationKind.ROOM_COOLING_DISABLE, room, unitCode);
        RoomSimulationSession session = operableRoom(request);
        CoolingSystem cooling = SiteOperationTargets.roomCoolingUnit(request, session);
        execute(OperationSubject.ofUnit(request.operation(), room, unitCode),
                () -> cooling.setEnabled(unitCode, enabled));
    }

    /**
     * Puts a dedicated rack cooling unit of one room into or out of service, between two ticks.
     *
     * <p>Same shape as {@link #setRoomCoolingUnitEnabled(RoomCode, String, boolean)} and the same
     * guarantees: the order is explicit and never a toggle, it is idempotent, it applies
     * synchronously on the owning thread, and nothing of the controller is handed out. What differs
     * is the <b>family</b>: this addresses the dedicated equipment of a rack, which has its own
     * controller, its own codes and its own place in the thermal model, and the two families are
     * never mixed. A room-unit code given here is refused, as is a dedicated code given there.
     *
     * <p>The unit is named by its <b>code</b>, which is the whole command path for this family; the
     * rack it serves is resolved from the unit's own definition, by its complete
     * {@link com.cpz.sim.datacenter.model.RackLocation} — column and rack code together, because
     * two columns may declare the same rack code. A room that declares no dedicated cooling at all,
     * which includes every room built on the conventional thermal route, refuses the order rather
     * than pretending the equipment is merely unknown.
     *
     * <h2>What it changes, and what it does not</h2>
     * <p>Only whether that one unit is in service. The coupled room system reads that state on the
     * next tick and derives everything else from it as it already did: the unit's electrical power,
     * its airflow and its nominal cooling capacity when in service, zero for all three when not.
     * Nothing here writes local air, rated capacity, heat-rejection destination or the electrical
     * ledger, and nothing here counts a watt: the physical consequences stay in the model, inside
     * the room that owns them, and the electrical consumption goes on being counted exactly once,
     * where it already was.
     *
     * <p>As with every targeted order, no tick moves and no publication is replaced: the effect is
     * visible in the next confirmed tick and nowhere earlier.
     *
     * @param room the room that declares the unit, required
     * @param unitCode the local code of a dedicated rack cooling unit of that room, required
     * @param enabled {@code true} to put the unit into service, {@code false} to take it out
     *
     * @throws SiteOperationRejectedException if the site is failed, closed, advancing or being
     *         restarted, if either identity is missing, if the site declares no such room, if the
     *         room has no dedicated rack cooling, if it declares no such dedicated unit, or if the
     *         code names a unit of the other cooling family. Nothing is touched
     * @throws DatacenterSiteOperationException if the change itself fails once it has begun, which
     *         leaves the site {@code FAILED} and requiring a restart
     */
    void setRackCoolingUnitEnabled(RoomCode room, String unitCode, boolean enabled) {
        SiteOperationRequest request = SiteOperationRequest.ofUnit(enabled
                ? SiteOperationKind.RACK_COOLING_ENABLE
                : SiteOperationKind.RACK_COOLING_DISABLE, room, unitCode);
        RoomSimulationSession session = operableRoom(request);
        SiteOperationTargets.RackUnit target = SiteOperationTargets.rackCoolingUnit(request, session);
        execute(OperationSubject.ofRackUnit(request.operation(), room, unitCode,
                        target.definition().rackLocation()),
                () -> target.system().setEnabled(unitCode, enabled));
    }

    /**
     * Switches an installed server off by operator command.
     *
     * <p>Availability becomes the operator's: the server stops taking part in the input stage of
     * its room, draws no power and carries no utilization, and it stays that way until somebody
     * switches it on again. Nothing else about it is written here — not its load, not its power,
     * not its temperature and not its health — those follow from the status the model already owns.
     *
     * <p><b>It works in thermal shutdown too, and that is the point.</b> A server the protection
     * controller shut down is waiting for its own conditions to be met; an explicit power-off takes
     * it over, which cancels that automatic recovery and any restart already asked for, exactly as
     * {@code Server} defines it. The server is {@code OFFLINE} either way, but what it is waiting
     * for is not the same, and after this order it is waiting for nothing.
     *
     * <p>Idempotent. Repeating it on a server that is already switched off asks for the state it is
     * already in and changes nothing.
     *
     * @param room the room that installs the server, required
     * @param location the position of the server in that room, required
     *
     * @throws SiteOperationRejectedException if the site cannot accept the order, if either
     *         identity is missing, if the site declares no such room, if the room has no such
     *         position, or if the position is a declared but empty slot. Nothing is touched
     * @throws DatacenterSiteOperationException if the change itself fails once it has begun
     */
    void powerOffServer(RoomCode room, ServerLocation location) {
        SiteOperationRequest request =
                SiteOperationRequest.ofServer(SiteOperationKind.SERVER_POWER_OFF, room, location);
        Server server = resolveServer(request);
        execute(OperationSubject.ofServer(request.operation(), room, location),
                () -> server.setStatus(HardwareStatus.OFFLINE));
    }

    /**
     * Switches an installed server back on after an operator switched it off.
     *
     * <p>Only that. The order restores the availability an operator took away, and it never
     * overrides the protection controller: a server in <b>thermal shutdown</b> is refused outright,
     * because switching it on directly would be a way round the temperature, the minimum time and
     * the policy its own model requires. A thermal restart has to be asked for instead, with
     * {@link #requestServerThermalRestart(RoomCode, ServerLocation)}.
     *
     * <p>The two cases are told apart by the <b>protection state</b>, not by the status: a server
     * that is {@code OFFLINE} because an operator switched it off and one that is {@code OFFLINE}
     * because it overheated look identical from the status alone, and only one of them may be
     * switched on here.
     *
     * <p><b>A server that is already operating is left exactly as it is.</b> The order is
     * idempotent, and idempotent here means doing nothing at all, not writing a healthy status over
     * whatever the health stage decided: a server in {@code ALERT} is operating, so repeating a
     * power-on must not clear its alert. Health belongs to the health stage, and this order never
     * writes it.
     *
     * @param room the room that installs the server, required
     * @param location the position of the server in that room, required
     *
     * @throws SiteOperationRejectedException if the site cannot accept the order, if either
     *         identity is missing, if the site declares no such room, if the room has no such
     *         position, if the position is a declared but empty slot, or if the server is in
     *         thermal shutdown. Nothing is touched
     * @throws DatacenterSiteOperationException if the change itself fails once it has begun
     */
    void powerOnServer(RoomCode room, ServerLocation location) {
        SiteOperationRequest request =
                SiteOperationRequest.ofServer(SiteOperationKind.SERVER_POWER_ON, room, location);
        Server server = resolveServer(request);
        if (server.getThermalProtectionState() == ThermalProtectionState.SHUTDOWN)
            throw request.reject(SiteOperationReason.THERMAL_SHUTDOWN_BLOCKS_POWER_ON);
        // Already operating: the order asks for the state it is in, so the health of this tick -
        // ALERT included - is left to the stage that owns it.
        if (server.getStatus() != HardwareStatus.OFFLINE) return;
        execute(OperationSubject.ofServer(request.operation(), room, location),
                () -> server.setStatus(HardwareStatus.OK));
    }

    /**
     * Asks a thermally shut-down server to come back as soon as its own conditions allow.
     *
     * <p>It is a <b>request</b>, not a restart. What it does is record that an operator wants the
     * server back; whether and when it comes back is decided by the protection controller on a
     * later tick, which still requires the temperature to have fallen to the restart threshold and
     * the minimum shutdown time to have passed. Neither condition can be waived from here, and the
     * request does not shorten, skip or re-evaluate either of them.
     *
     * <p>Under an automatic restart policy the controller needs no request at all, and this order
     * then adds nothing to what it would have done by itself. Under a manual policy the request is
     * what the controller is waiting for, on top of the two conditions.
     *
     * <p>A server that is <b>not</b> in thermal shutdown is refused: there is nothing to recover
     * from. That includes a server an operator switched off, and every server of a room whose input
     * mode installs no protection controller. An explicit power-off afterwards cancels a request
     * already made, because it takes availability over.
     *
     * <p>Idempotent: asking again asks for the same thing.
     *
     * @param room the room that installs the server, required
     * @param location the position of the server in that room, required
     *
     * @throws SiteOperationRejectedException if the site cannot accept the order, if either
     *         identity is missing, if the site declares no such room, if the room has no such
     *         position, if the position is a declared but empty slot, or if the server is not
     *         thermally shut down. Nothing is touched
     * @throws DatacenterSiteOperationException if the change itself fails once it has begun
     */
    void requestServerThermalRestart(RoomCode room, ServerLocation location) {
        SiteOperationRequest request = SiteOperationRequest.ofServer(
                SiteOperationKind.SERVER_THERMAL_RESTART_REQUEST, room, location);
        Server server = resolveServer(request);
        if (server.getThermalProtectionState() != ThermalProtectionState.SHUTDOWN)
            throw request.reject(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN);
        execute(OperationSubject.ofServer(request.operation(), room, location),
                server::requestThermalRestart);
    }

    /**
     * The validation every availability order shares: the guards, the room, then the position.
     *
     * <p>It resolves and checks only; the transition each order allows is its own business, and it
     * is checked afterwards, still before anything is written.
     */
    private Server resolveServer(SiteOperationRequest request) {
        return SiteOperationTargets.installedServer(request, operableRoom(request));
    }

    /**
     * Resolves the room a targeted operation would address, without addressing it.
     *
     * <p>It runs exactly the two checks every targeted operation starts with — the common guards of
     * the site, then the resolution of the room — and stops there. Nothing is changed: no unit, no
     * server, no clock, no capture, no publication and no history, so this answers whether a request
     * <em>could</em> name that room right now, and costs the site nothing whether it could or not.
     *
     * <p>The two checks are ordered on purpose. A site that cannot accept work refuses before it looks
     * a room up, so a caller is never told that a room exists by a site that would not have acted on
     * it anyway, and never told that a room is unknown when the real answer is that the site is
     * failed, closed or busy.
     *
     * <p>What comes back is the room's own code, taken from the resolved session. It is the identity
     * the site holds, not the one the caller supplied — they are equal, because resolution is exact —
     * and it carries nothing else: no session, model, system, engine or source is reachable through
     * it.
     *
     * @param operation the order being resolved, named in a refusal even when nothing else resolves
     * @param room the room code to resolve, which must be supplied even by a single-room site
     * @return the code of the resolved room
     *
     * @throws SiteOperationRejectedException if the site is failed, closed, advancing or being
     *         restarted, if {@code room} is {@code null}, or if the site declares no room with
     *         exactly that code
     */
    RoomCode resolveRoomTarget(SiteOperationKind operation, RoomCode room) {
        return operableRoom(SiteOperationRequest.ofRoom(operation, room)).roomCode();
    }

    /**
     * The first two steps of every targeted operation: the guards, then the room.
     *
     * <p>Private on purpose. It hands back the <b>live session</b>, which is the one thing a caller
     * outside this object must never hold, so only the operations of this coordinator reach it and
     * {@link #resolveRoomTarget(SiteOperationKind, RoomCode)} reduces it to an identity before
     * answering. Both steps belong to the validation phase: when either refuses, nothing of the site
     * has been touched and nothing needs undoing.
     *
     * @param request what the caller asked for, carried into any refusal unchanged
     * @return the owned session of that room
     *
     * @throws SiteOperationRejectedException if the site cannot accept the operation or the room does
     *         not resolve
     */
    private RoomSimulationSession operableRoom(SiteOperationRequest request) {
        requireOperable(request);
        return SiteOperationTargets.room(request, sessions);
    }

    /**
     * Requires the site to be standing still and able to accept a targeted operation.
     *
     * <p>A targeted operation applies <b>between</b> two ticks, synchronously, on the thread that owns
     * the site. Six conditions make that impossible, and all six are refused before the request is
     * looked at any further:
     * <ul>
     *   <li>the site is {@code FAILED}: it is stopped until a restart rebuilds it, and changing an
     *       entity of a site nobody may advance would only add to what has to be thrown away;</li>
     *   <li>the site is closed: nothing it did afterwards could be made durable;</li>
     *   <li>the site is advancing, which is where a workload source and a publication observer run.
     *       The rooms are half-way through a tick — some behind it, one inside it, the rest ahead of
     *       it — so a change made from there would land in the middle of a step and be visible in a
     *       capture of a tick it was never part of;</li>
     *   <li>the site is being restarted, where the candidate sessions are half-prepared and the old
     *       ones are still in place: a change would be made to a session that is about to be dropped,
     *       or to one that is about to replace it, and neither is the site the caller meant;</li>
     *   <li>the site is in the execution phase of another targeted operation, which is where a
     *       {@link SiteOperationObserver} runs: a second change started from there would be made
     *       from inside the first, and a failure could no longer say which one was under way;</li>
     *   <li>the site has {@linkplain #planCompleted() finished its plan}: an order becomes visible
     *       in the <b>next</b> confirmed tick and never earlier, and a finished run has no next
     *       tick. Carrying the change out anyway would leave the entity in a state no capture ever
     *       recorded and no query can report, on a site whose published pair can no longer move.</li>
     * </ul>
     *
     * <p>{@code READY} and {@code ACTIVE} both accept, including before the very first tick: a site
     * standing at the origin is at rest, and an order given there simply takes effect on tick
     * {@code 1}. Waiting for a step to have happened would make the first tick impossible to prepare.
     *
     * <p>A finished plan is <b>not</b> a fourth state. The site stays {@code ACTIVE}, open and
     * healthy, and goes on answering every query, closing, retrying its archive and restarting; a
     * {@link #restart()} opens a run that accepts orders again. What ends is only the possibility of
     * a further tick, and with it the possibility of an order having any effect. A site with no plan
     * is never finished, so none of this applies to the purely generated route.
     *
     * <p>A refusal here is <b>not an attempt</b>. It releases no guard, replaces no diagnosis, leaves
     * the state, the confirmed tick, the published snapshot and the history exactly as they were, and
     * never puts the site into {@code FAILED}: only the outermost advance or rebuild clears its own
     * flag, in its own {@code finally}, and a rejected operation never set one.
     *
     * <p>It refuses <b>before anything is looked up</b>, and the refusal still carries the whole
     * request: the room and the entity the caller named are reported back, because they are what was
     * asked for. Reporting them is not a claim that they exist — nothing was consulted to find out,
     * and the site would not say so even if it had been. That is the difference between the
     * requested target and the resolved one.
     *
     * @param request what the caller asked for, carried into the refusal unchanged
     *
     * @throws SiteOperationRejectedException if the site cannot accept a targeted operation now
     */
    private void requireOperable(SiteOperationRequest request) {
        if (state == State.FAILED || closed || advancing || restarting || operating
                || planCompleted())
            throw request.reject(SiteOperationReason.SITE_NOT_OPERABLE);
    }

    /**
     * Runs the mutation of a targeted operation, and stops the site if it fails once it has begun.
     *
     * <p>This is the <b>execution</b> phase, and it starts only once validation has passed: the
     * guards admitted the site, the room resolved and the entity resolved. Everything before this
     * call can refuse without consequence, because nothing has been touched; from this call on, an
     * exception means the opposite — the change was under way and <b>may be partial</b>.
     *
     * <p>The phase is decided by the <b>point of execution</b>, never by the type of what was
     * thrown. A {@link SiteOperationRejectedException} raised during validation never reaches this
     * method, and one raised from inside {@code mutation} would be treated exactly like any other
     * failure of a change that had already begun, because by then it is one.
     *
     * <p>A failure here stops the site: the state becomes {@code FAILED}, an immutable
     * {@link SiteOperationFailure} is retained and the original exception is thrown inside a
     * {@link DatacenterSiteOperationException}, wrapped exactly once. Nothing is rolled back,
     * retried or compensated, and no advance is invented to carry the failure: the confirmed tick,
     * the snapshot published with it, the history of the run and the durable archive are left
     * exactly as the last complete advance left them, same instances included. The diagnosis of a
     * failed advance and that of a failed restart are left alone too, so the three never overwrite
     * one another. Only a restart produces a site that may be advanced again.
     *
     * <p>An {@link Error} is not caught and keeps propagating untouched, as it does everywhere else
     * in this class.
     *
     * @param subject what the operation was addressing, for the diagnosis
     * @param mutation the change itself, which is the only thing allowed to fail here
     */
    private void execute(OperationSubject subject, Runnable mutation) {
        operating = true;
        try {
            operationObserver.beforeMutation(subject.operation(), subject.room());
            mutation.run();
            operationObserver.afterMutation(subject.operation(), subject.room());
        } catch (RuntimeException exception) {
            state = State.FAILED;
            lastOperationFailure = subject.failed(published.tick(), exception);
            throw new DatacenterSiteOperationException(lastOperationFailure, exception);
        } finally {
            operating = false;
        }
    }

    /**
     * What one targeted operation is addressing, as the values a diagnosis would need.
     *
     * <p>It exists so that the execution phase can describe a failure without asking anything of a
     * session, a system or a model after that failure — which would mean reading a state nobody can
     * vouch for. Everything it holds was known before the change started, and all of it is
     * immutable. At most one entity component is present, because an operation addresses one entity.
     */
    private record OperationSubject(
            SiteOperationKind operation,
            RoomCode room,
            Optional<String> unitCode,
            Optional<RackLocation> rack,
            Optional<ServerLocation> server
    ) {

        /** An operation addressing a cooling unit of a room, of either family. */
        static OperationSubject ofUnit(SiteOperationKind operation, RoomCode room, String unitCode) {
            return new OperationSubject(operation, room, Optional.of(unitCode), Optional.empty(),
                    Optional.empty());
        }

        /** An operation addressing an installed server at one position of a room. */
        static OperationSubject ofServer(SiteOperationKind operation, RoomCode room,
                ServerLocation server) {
            return new OperationSubject(operation, room, Optional.empty(), Optional.empty(),
                    Optional.of(server));
        }

        /**
         * An operation addressing a dedicated unit, which also names the rack it serves.
         *
         * <p>The rack is the complete location the unit's own definition declares, read while the
         * unit was being resolved, so a diagnosis can say which rack was affected without asking a
         * controller anything after a failure.
         */
        static OperationSubject ofRackUnit(SiteOperationKind operation, RoomCode room, String unitCode,
                RackLocation rack) {
            return new OperationSubject(operation, room, Optional.of(unitCode), Optional.of(rack),
                    Optional.empty());
        }

        /** Turns this subject and a cause into the immutable diagnosis of a failed execution. */
        SiteOperationFailure failed(SimulationTick lastCompletedTick, RuntimeException cause) {
            return new SiteOperationFailure(operation, room, unitCode, rack, server,
                    lastCompletedTick, cause.getClass(), messageOf(cause));
        }
    }

    /**
     * Returns what is known about the targeted operation that failed, if one did.
     *
     * <p>Empty until an operation fails <b>after its execution began</b>, and emptied again by a
     * successful {@link #restart()}. A request that was merely refused never appears here: it
     * carries its own {@link SiteOperationRejection}, it changed nothing and it left the site
     * usable, so there is nothing for a site to remember about it.
     *
     * <p>It is kept apart from {@link #lastFailure()} and {@link #lastRestartFailure()}, which
     * belong to advancing and to rebuilding. An operation that fails records only this one, and a
     * site can therefore report why its last advance stopped it and why an order could not be
     * carried out without either diagnosis hiding the other.
     *
     * @return the diagnosis of the failed operation, or empty when none failed
     */
    Optional<SiteOperationFailure> lastOperationFailure() {
        return Optional.ofNullable(lastOperationFailure);
    }

    /**
     * Advances the whole site exactly one tick.
     *
     * <p>One call is one attempt, and an attempt either confirms a new global tick or fails. The site
     * must be {@link State#READY} or {@link State#ACTIVE}: a {@code FAILED} site rejects the call
     * before any room is touched, and that rejection is not an attempt, so it changes nothing.
     *
     * <p><b>Not reentrant.</b> It cannot be called from inside another advance, nor from inside a
     * {@link #restart()}, which are the two places an observer runs. Such a call is rejected before an
     * attempt exists: it looks at no room, advances nothing, diagnoses nothing, and leaves the state,
     * the confirmed tick, the published snapshot and the protection of the operation already in
     * progress untouched, so only that outer operation ever releases it. If the observer lets the
     * rejection escape, the outer operation treats it as any other failure of the stage it was in; if
     * it swallows it and returns normally, the outer operation carries on and can still finish.
     *
     * <p>The attempt starts from the last confirmed global tick, computes the next one with exact
     * arithmetic, requires every room to stand exactly on that confirmed tick, and only then advances
     * the rooms one by one in declaration order, checking each one landed where it was asked to.
     *
     * <p><b>Two traversals, then one write.</b> Only once the whole site has advanced does a second
     * traversal take the captures, one per room, again in declaration order, each one from the very
     * session its key holds. Those captures become a candidate {@link DatacenterSiteSnapshot}, which is
     * validated and aggregated in full, and only then are the tick and that snapshot confirmed
     * together, as one pair, in a single write that cannot fail. A complete, verified advance followed
     * by a complete, verified publication is what proves the tick finished; until that write, a reader
     * sees the previous pair and the previous state.
     *
     * <p>On failure the site becomes {@code FAILED}, the published pair is left untouched — the same
     * tick and the same snapshot instance it already held, or none if it held none — a
     * {@link SiteStepFailure} describing the attempt is retained and thrown inside a
     * {@link DatacenterSiteCoordinationException} whose direct cause is the original exception, wrapped
     * exactly once. That holds wherever the attempt was: a room that threw, a capture that threw, or a
     * candidate the site snapshot refused. The rooms are neither rewound nor retried, and no partial
     * map, candidate or aggregate is ever published; see the class note on confirming time versus
     * undoing work. A thermal alert or an {@code OFFLINE} server is a valid simulated state, not a
     * failure: only an exception is.
     *
     * @return the global tick this call confirmed, equal to what {@link #lastCompletedTick()} returns
     *         from now on, and the tick of the snapshot {@link #lastSnapshot()} now holds
     *
     * @throws IllegalStateException if the site is already advancing, if it is being restarted, or if
     *         it is {@code FAILED}; thrown before any room is touched and without replacing the
     *         diagnosis of a failed attempt or releasing the guard of the operation in progress
     * @throws DatacenterSiteCoordinationException if the attempt fails, carrying the diagnosis and the
     *         original exception as its cause
     */
    SimulationTick step() {
        if (advancing)
            throw new IllegalStateException("the site is already advancing and cannot be advanced again"
                    + " from inside that advance");
        if (restarting)
            throw new IllegalStateException("the site is being restarted and cannot advance from inside"
                    + " that restart");
        if (operating)
            throw new IllegalStateException("the site is carrying out a targeted operation and cannot"
                    + " advance from inside that operation");
        if (state == State.FAILED)
            throw new IllegalStateException("the site failed and cannot advance until it is restarted;"
                    + " last confirmed global tick " + published.tick().index());
        if (closed)
            throw new IllegalStateException("the site is closed and cannot advance");
        // Normal end. A run that has confirmed every point its plan names is finished, and asking
        // it for one more is rejected here: before the guard is taken, before a target is computed
        // and before anything is touched. It is not an attempt, so the state stays ACTIVE, the
        // published pair stays exactly as the last confirmation left it, and no diagnosis is
        // written. Asking again changes nothing again.
        if (plan != null && published.tick().index() >= plan.points())
            throw new IllegalStateException("the run replays " + plan.points() + " points and has"
                    + " confirmed all of them; it cannot advance past the end of its plan");
        StepAttempt attempt = new StepAttempt();
        advancing = true;
        try {
            // The first barrier. A durable archive that has already failed stops the site here,
            // before a single room runs, rather than letting it run further and further ahead of
            // a disk it is known not to be reaching. The phase only moves when the barrier
            // actually fires, so a failure of the target arithmetic still reports its own phase.
            Optional<SiteArchiveFailure> durable = archive.failure();
            if (durable.isPresent()) {
                attempt.checkingArchive();
                throw new SiteArchiveException(durable.orElseThrow().describe(),
                        durable.orElseThrow().durablePath(), null);
            }
            SimulationTick target = attempt.targetComputed(nextTick());
            requireRoomsAt(sessions, published.tick(),
                    "is not at the last confirmed global tick", attempt);
            // The second barrier, and the last thing before the first engine of the tick. Every
            // replayed room is asked whether it can answer this tick's instant, all of them before
            // any of them runs, so an unusable observation in the last room stops the first one
            // from advancing. It selects and discards: no synthetic source is consumed, no
            // generator moves and no clock is touched.
            if (coverage != null) {
                attempt.checkingDatasets();
                coverage.require((int) target.index());
            }
            advanceRooms(target, attempt);
            return confirm(prepare(target, attempt));
        } catch (RuntimeException exception) {
            // Whatever the history had prepared for this tick goes with the tick. Dropping it changes
            // nothing a reader can see and evicts nothing: the windows still hold every entry they
            // held before the attempt, down to the ones a confirmation would have pushed out.
            history.discardPrepared();
            archive.releaseReservation();
            state = State.FAILED;
            lastFailure = attempt.diagnose(published.tick(), roomCodes(), exception);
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
     * {@link #step()} afterwards confirms tick {@code 1} again, and publishes the snapshot of it.
     *
     * <p>It also takes the publication back to the origin: {@link #lastSnapshot()} is empty again, the
     * way it was before the first advance. Snapshots the caller kept are untouched by this — they are
     * values, not views, and they go on describing the run that produced them.
     *
     * <p>The candidate sessions are assembled and checked, and the pair that will replace the published
     * one is prepared, <b>before</b> anything of this coordinator is touched. Only once all of that
     * succeeds is the whole set replaced, the pair put back to the origin with no snapshot, both
     * diagnoses cleared and the state left {@code READY}; that last part cannot fail, so a restart
     * never leaves half a substitution behind — new sessions next to an old publication, or the other
     * way round. If the assembly or the check throws, the candidate is dropped, the site becomes
     * {@code FAILED}, the previous sessions stay as they were and are not used to advance again, and
     * the published tick, the published snapshot and {@link #lastFailure()} are left exactly as they
     * were, same instances included. What such a failure leaves is {@link #lastRestartFailure()}, and
     * the original exception propagates unwrapped: a failed restart is not a failed advance, so it
     * never produces a {@link DatacenterSiteCoordinationException}.
     *
     * <p><b>Not reentrant, in either direction.</b> It cannot be called from inside a {@link #step()},
     * which is where a workload observer runs: rebuilding there would replace the sessions a traversal
     * is walking. And from inside a rebuild, where a {@link SitePublicationObserver} runs between the
     * stages below, neither {@link #step()} nor another {@code restart()} may be started: the candidate
     * is half-prepared and the old sessions are still in place, so a nested advance would move rooms
     * this rebuild is about to drop and publish a tick the site never reached, and a nested rebuild
     * would replace the sessions and the publication this one is still deciding about. Both are
     * rejected before anything is touched — sessions, clocks, observers, state, diagnoses and guards
     * alike — and a rejection is <b>not an attempt</b>: it records no diagnosis and releases no guard,
     * which only the outermost call does, in its {@code finally}, whether it succeeds or fails.
     *
     * <p>What the observer does with a rejection is its own business. Swallowing it and returning lets
     * this rebuild finish normally; letting it escape fails this rebuild, and only this one, in the
     * stage it was really in. Queries stay available throughout and keep answering with the publication
     * that has not been replaced yet.
     *
     * <p>Both stages are announced to the {@link SitePublicationObserver} from inside the stage they
     * belong to, which is how code inside the package can watch, or interrupt, a rebuild that reads no
     * source and would otherwise be unobservable.
     *
     * @throws IllegalStateException if called while {@link #step()} is running, or from inside another
     *         {@code restart()}; thrown before anything is assembled or replaced, and without
     *         replacing a diagnosis or releasing the guard of the rebuild already in progress
     * @throws DatacenterConfigValidationException if the site no longer assembles, which would mean the
     *         definition it was built from had changed underneath
     * @throws DatacenterBuildException if a room cannot be built or assembled
     * @throws RuntimeException propagated unwrapped from the assembly or from the checks
     */
    void restart() {
        if (closed)
            throw new IllegalStateException("the site is closed and cannot be restarted");
        if (advancing)
            throw new IllegalStateException("the site cannot be restarted while it is advancing");
        if (restarting)
            throw new IllegalStateException("the site is already being restarted and cannot be restarted"
                    + " again from inside that restart");
        if (operating)
            throw new IllegalStateException("the site is carrying out a targeted operation and cannot be"
                    + " restarted from inside that operation");

        restarting = true;
        try {
            State previous = state;
            SimulationTick origin = new SimulationTick(0L, Duration.ZERO, timeStep);
            Map<RoomCode, RoomSimulationSession> candidate;
            Map<RoomCode, Datacenter> rebuiltModels;
            try {
                publicationObserver.beforeRestartStage(SiteRestartFailurePhase.ASSEMBLY);
                // The definition and the observations are the whole basis of a rebuild. The
                // workbooks are not reopened: `datasets` holds what was read when this site was
                // built, so a run restarts the same even if its files are long gone.
                rebuiltModels = new DatacenterSiteFactory().create(site);
                candidate = sessionFactory.create(site, timeStep, seedPolicy, datasets, rebuiltModels);
            } catch (RuntimeException exception) {
                throw restartFailed(SiteRestartFailurePhase.ASSEMBLY, previous, exception);
            }
            Publication restarted;
            SiteDatasetCoverage recovered;
            try {
                publicationObserver.beforeRestartStage(SiteRestartFailurePhase.VERIFICATION);
                requireConsistentAssembly(site, candidate, origin);
                // Bound to the rooms this rebuild just installed, and required to reach the whole
                // grid again before the candidate is adopted.
                recovered = datasets == null ? null
                        : SiteDatasetCoverage.of(datasets, rebuiltModels);
                if (recovered != null) recovered.requireAll();
                restarted = Publication.atOrigin(origin);
            } catch (RuntimeException exception) {
                throw restartFailed(SiteRestartFailurePhase.VERIFICATION, previous, exception);
            }

            SiteSeriesIdentity reopenedIdentity;
            SiteHistoryStore reopened;
            try {
                publicationObserver.beforeRestartStage(SiteRestartFailurePhase.HISTORY_PREPARATION);
                // A new run, with a new identity: the ticks of the run that ends here can never be
                // mistaken for the ticks of the one that begins, however alike their numbers look.
                // The history and the archive of the new run share it, so memory and disk agree.
                reopenedIdentity = SiteSeriesIdentity.of(site, timeStep);
                reopened = new SiteHistoryStore(reopenedIdentity, historyPolicy);
            } catch (RuntimeException exception) {
                throw restartFailed(SiteRestartFailurePhase.HISTORY_PREPARATION, previous, exception);
            }
            SiteDurableArchive reopenedArchive;
            try {
                publicationObserver.beforeRestartStage(SiteRestartFailurePhase.ARCHIVE_PREPARATION);
                // The previous run is drained and closed before the new one is opened, so no
                // publication of the old run can ever land in the new run's files. A failure here
                // leaves everything of the old run in place, its pending publications included.
                archive.close();
                reopenedArchive = openArchive(reopenedIdentity);
            } catch (RuntimeException exception) {
                throw restartFailed(SiteRestartFailurePhase.ARCHIVE_PREPARATION, previous, exception);
            }

            // Nothing below can fail: the sessions, the publication and the history are adopted
            // together, each one already complete, so there is no point at which one of them has been
            // replaced and not the others. Nothing of the old set, the old publication or the old
            // history is kept.
            sessions = candidate;
            coverage = recovered;
            published = restarted;
            identity = reopenedIdentity;
            history = reopened;
            archive = reopenedArchive;
            lastFailure = null;
            lastRestartFailure = null;
            lastOperationFailure = null;
            state = State.READY;
        } finally {
            restarting = false;
        }
    }

    /**
     * Records a failed restart and hands back the original exception to throw.
     *
     * <p>It touches only what a failed restart owns: the state and the restart diagnosis. The sessions,
     * the published pair — tick and snapshot alike — and the diagnosis of a failed advance are left
     * untouched, so a site that was stopped by an advance keeps saying why, and one that had published
     * a step keeps publishing that very step.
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
        lastRestartFailure = new SiteRestartFailure(phase, previous, published.tick(),
                exception.getClass(), messageOf(exception));
        return exception;
    }

    /**
     * Reads the message of a cause, once, without letting it hide itself.
     *
     * <p>Both diagnoses keep the message of the original exception, so both have to ask it for one, and
     * {@link Throwable#getMessage()} is overridable: an exception is free to throw from it. That
     * secondary failure would be raised in the middle of building a diagnosis — inside the {@code catch}
     * of an advance, or inside the recording of a failed restart — and it would escape in place of the
     * original, leaving the field that should hold the diagnosis unwritten and the site stopped with
     * nothing to show, or with what a previous failure had left there. The cause that matters would be
     * gone, replaced by the complaint of its own accessor.
     *
     * <p>So the one call that can misbehave is the one that is guarded, and nothing else: the
     * {@code try} covers the read and only the read, never the computation of a diagnosis around it. A
     * message that comes back is kept whole, {@code null} becomes an absent message, and a read that
     * throws becomes an absent message too — the same answer, because in both cases the cause said
     * nothing. <b>An absent message is not an absent diagnosis</b>: the type of the cause, the phase and
     * everything else are recorded either way, and the original exception itself stays reachable, the
     * advance through {@link DatacenterSiteCoordinationException#getCause()} and the restart because it
     * propagates unwrapped.
     *
     * <p>What it does <b>not</b> do: it tries nothing else once the read failed, because
     * {@link Throwable#toString()} and {@link Throwable#getLocalizedMessage()} go through the same
     * overridable accessor and would fail the same way, and because parsing a text is not how this
     * package learns anything. It catches {@link RuntimeException} alone, so an {@link Error} keeps
     * propagating untouched. It leaves the cause exactly as it found it: nothing is suppressed onto it,
     * and the secondary exception is neither stored, logged nor re-thrown — it is dropped, which is the
     * only thing that keeps the original one visible.
     *
     * @param cause the original exception, read exactly once
     * @return its message, or empty when it had none or could not produce one
     */
    private static Optional<String> messageOf(RuntimeException cause) {
        try {
            return Optional.ofNullable(cause.getMessage());
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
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
        SimulationTick confirmed = published.tick();
        return new SimulationTick(
                Math.incrementExact(confirmed.index()),
                confirmed.elapsedTime().plus(timeStep),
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
     * clocks again. Returning normally records one more thing: that the traversal reached its end with
     * every room behind it, which is what a later failure must not be allowed to contradict.
     *
     * <p><b>Nothing is captured here.</b> Advancing and capturing are two separate traversals, and this
     * one only advances: interleaving them would capture rooms of a step the site has not finished
     * taking, and a failure of a later room would leave captures of a tick that never completed.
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
        attempt.roomsAdvanced();
    }

    /**
     * Builds the pair that would be published, without publishing any part of it.
     *
     * <p>Reached only once <b>every</b> room advanced and was verified, which is why capturing is a
     * second traversal and not something interleaved with the first: a capture describes a completed
     * local step, and until the last room returns there is no completed <em>site</em> step to describe.
     *
     * <p>Each entry is taken whole. The key and the session come from the same {@link Map.Entry}, so
     * the identity a capture is filed under is the identity of the session that produced it, never a
     * position, a guess or a second lookup; that the two agree is checked anyway, because a key holding
     * a foreign session would file a room's step under another room's name and nothing downstream could
     * tell. The live clock of the room is then required to still stand exactly on the target, all three
     * components compared, and only then is {@link RoomSimulationSession#captureCurrentStep()} called,
     * once per room. A code that is already in the map stops the attempt instead of overwriting what it
     * holds.
     *
     * <p>Both stages are announced to the {@link SitePublicationObserver} just before they happen, with
     * the attempt already standing in their phase, which is the only way code inside the package can
     * watch or interrupt them: nothing is read from a source here, so a workload observer never runs.
     *
     * <p>The captures are assembled into a {@link DatacenterSiteSnapshot} exactly once, which validates
     * the membership of every room, the common tick and the aggregate of the site, and refuses anything
     * incoherent. Nothing of this reaches a field: the map is local, the candidate is returned, and an
     * exception anywhere here leaves the published pair exactly as it was.
     *
     * @param target the tick every room was asked for and is expected to be standing on
     * @param attempt tracking of this attempt, updated as the capture traversal advances
     * @return the candidate pair, complete and verified
     *
     * @throws IllegalStateException if a key and its session disagree, if a room no longer stands on
     *         {@code target}, if a room code repeats, or if the snapshot does not carry {@code target}
     * @throws RuntimeException propagated unchanged from a failing capture or from the site snapshot
     */
    private Publication prepare(SimulationTick target, StepAttempt attempt) {
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        for (Map.Entry<RoomCode, RoomSimulationSession> entry : sessions.entrySet()) {
            RoomCode code = entry.getKey();
            RoomSimulationSession session = entry.getValue();
            attempt.capturingRoom(code);
            if (!code.equals(session.roomCode()))
                throw new IllegalStateException("room '" + code.value() + "' holds the session of room '"
                        + session.roomCode().value() + "' and cannot be captured under that code");
            SimulationTick observed = session.currentTick();
            if (!target.equals(observed)) {
                attempt.disagreedOn(SiteStepFailurePhase.ROOM_CAPTURE, target, observed);
                throw new IllegalStateException("room '" + code.value() + "' no longer stands on the"
                        + " requested tick: expected " + target + ", found " + observed);
            }
            if (captures.containsKey(code))
                throw new IllegalStateException("room '" + code.value() + "' was offered twice by the"
                        + " owned sessions and would overwrite its own capture");
            publicationObserver.beforeCapture(code, target);
            captures.put(code, session.captureCurrentStep());
        }

        attempt.assemblingSnapshot();
        publicationObserver.beforeAssembly(target);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site, target, captures);
        if (!target.equals(snapshot.tick()))
            throw new IllegalStateException("the site snapshot does not carry the requested tick:"
                    + " expected " + target + ", found " + snapshot.tick());
        attempt.recordingHistory();
        publicationObserver.beforeHistoryRecord(target);
        history.prepare(snapshot);
        // Room on the durable side is taken before the tick is confirmed, so that handing the
        // publication over afterwards cannot fail. This is the call that waits when the queue is
        // full, and the last one that can fail.
        attempt.reservingArchive();
        publicationObserver.beforeArchiveReservation(target);
        archive.reserve();
        return new Publication(target, snapshot);
    }

    /**
     * Publishes a tick the whole site completed, together with its snapshot.
     *
     * <p>Reached only after every room returned normally and was verified, every capture was taken and
     * the candidate was built and validated. <b>Nothing here can fail and nothing here calls out</b>:
     * two field writes, both on values that already exist, which is what makes the new pair appear to a
     * reader all at once. It moves {@code READY} to {@code ACTIVE}, or keeps {@code ACTIVE}.
     *
     * @param candidate the verified pair of tick and snapshot
     * @return the confirmed tick
     */
    private SimulationTick confirm(Publication candidate) {
        // The one transition of the owning thread. Three field writes and one write into a slot the
        // history reserved while the candidate was being prepared: nothing here allocates, validates,
        // projects or calls out, so there is no point between them at which the tick could fail to be
        // confirmed, and no observer runs in the middle of them.
        published = candidate;
        state = State.ACTIVE;
        history.commit();
        archive.publish(candidate.snapshot());
        return published.tick();
    }

    /**
     * The confirmed tick of a site and the snapshot of that step, as one immutable value.
     *
     * <p>Two things are true of every instance: the tick is the one the site last confirmed, and the
     * snapshot, when there is one, describes that very tick. Pairing them in one value is what lets a
     * confirmation be a single write, so the two can never be seen out of step with each other.
     *
     * @param tick the confirmed global tick, the origin included
     * @param snapshot the snapshot of that tick, or {@code null} at the origin, where no step ran and a
     *        snapshot would describe nothing
     */
    private record Publication(SimulationTick tick, DatacenterSiteSnapshot snapshot) {

        /** The publication of a site that has taken no step: a tick of origin and nothing to show. */
        static Publication atOrigin(SimulationTick origin) {
            return new Publication(origin, null);
        }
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
     * the type of what was thrown. A successful tick costs it a handful of field writes per room and
     * allocates no list, because the progress is kept as a count and a flag and turned into lists only
     * when diagnosing.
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

        /**
         * Whether the advancing traversal finished, every room included.
         *
         * <p>Set at the one point of execution where it becomes true, never deduced afterwards from a
         * count against a size. From there on the completed rooms are all of them and none is pending,
         * whatever a capture or the assembly of the snapshot does next: a room that advanced advanced,
         * and a later failure does not take that away from it.
         */
        private boolean everyRoomAdvanced;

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

        /** Records that the advancing traversal is over, with every declared room behind it. */
        void roomsAdvanced() {
            this.everyRoomAdvanced = true;
        }

        /** Records that this room is now being captured, with the whole site already advanced. */
        void capturingRoom(RoomCode code) {
            this.phase = SiteStepFailurePhase.ROOM_CAPTURE;
            this.room = code;
        }

        /** Records that the captures are now being assembled, which is about the site, not a room. */
        void assemblingSnapshot() {
            this.phase = SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY;
            this.room = null;
        }

        void recordingHistory() {
            this.phase = SiteStepFailurePhase.HISTORY_RECORD;
            this.room = null;
        }

        void checkingDatasets() {
            this.phase = SiteStepFailurePhase.DATASET_PRECHECK;
        }

        void checkingArchive() {
            this.phase = SiteStepFailurePhase.ARCHIVE_BARRIER;
            this.room = null;
        }

        void reservingArchive() {
            this.phase = SiteStepFailurePhase.ARCHIVE_RESERVATION;
            this.room = null;
        }

        /**
         * Turns the tracking into the immutable diagnosis of this attempt.
         *
         * <p>The room lists are sliced from the declared order by the progress this attempt recorded,
         * never by reading the clocks again, which after a failure would describe a site that has
         * already moved. There are three situations, and each one is decided by what the attempt knows
         * rather than by arithmetic that could run off the end of the list:
         * <ul>
         *   <li>before any room ran, every room is pending and none completed — the room this failure
         *       may name included, because it identifies a discrepancy, not a room that failed to run;</li>
         *   <li>during the advancing traversal, the rooms before the current one completed, the ones
         *       after it are pending, and the current one belongs to neither;</li>
         *   <li>once the traversal finished, which is where capturing and assembling happen, every room
         *       completed and none is pending. A capture that throws does not undo the advance of its
         *       own room, so that room stays among the completed ones <b>and</b> is still named, and a
         *       failure of the site as a whole names no room at all.</li>
         * </ul>
         *
         * <p>The arithmetic that failed is not repeated: the target is reported only if it had been
         * computed, and the message of the cause is read through {@link #messageOf(RuntimeException)},
         * the one call here that runs code the coordinator does not own.
         *
         * @param lastCompletedTick last confirmed global tick, left untouched by the failure
         * @param declared room codes in declaration order
         * @param cause the original exception, of which only type and message are kept
         * @return the diagnosis
         */
        SiteStepFailure diagnose(SimulationTick lastCompletedTick, List<RoomCode> declared,
                RuntimeException cause) {
            boolean beforeAnyRoomRan = phase == SiteStepFailurePhase.TARGET_PREPARATION
                    || phase == SiteStepFailurePhase.ROOM_READINESS_CHECK
                    || phase == SiteStepFailurePhase.DATASET_PRECHECK
                    || phase == SiteStepFailurePhase.ARCHIVE_BARRIER;
            List<RoomCode> completedRooms;
            List<RoomCode> pendingRooms;
            if (beforeAnyRoomRan) {
                completedRooms = List.of();
                pendingRooms = declared;
            } else if (everyRoomAdvanced) {
                completedRooms = declared;
                pendingRooms = List.of();
            } else {
                completedRooms = declared.subList(0, completed);
                pendingRooms = declared.subList(completed + 1, declared.size());
            }
            return new SiteStepFailure(phase, lastCompletedTick,
                    Optional.ofNullable(target), Optional.ofNullable(room),
                    completedRooms, pendingRooms,
                    Optional.ofNullable(expected), Optional.ofNullable(observed),
                    cause.getClass(), messageOf(cause));
        }
    }
}

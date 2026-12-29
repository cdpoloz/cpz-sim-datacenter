package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.workload.WorkloadSource;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Assembles one ready-to-start simulation session per room of a site.
 *
 * <p>This is the step that puts the three pieces together: the independent physical models of
 * {@link DatacenterSiteFactory}, the seeded input sources of {@link RoomInputSourceFactory} and the
 * runnable tick of {@link RoomSimulationSession}. Every room ends up with its own clock, engine,
 * composition, model and sources, and no room shares mutable state with another.
 *
 * <h2>Order of work</h2>
 * <ol>
 *   <li>the arguments are checked;</li>
 *   <li>the whole site is built <b>once</b> through {@link DatacenterSiteFactory}, which validates it
 *       and reports the accumulated diagnostics of every failing room. This factory delegates that
 *       site-wide validation and construction a single time and reuses the resulting models, so no model
 *       is ever rebuilt here. The input-source factories it calls afterwards may validate an individual
 *       definition again on their own, which this factory neither suppresses nor relies on;</li>
 *   <li>the declared seed overrides are checked against the rooms the site actually declares, before any
 *       source or session exists;</li>
 *   <li>the rooms are visited in declaration order, each one paired with its own model by
 *       {@link RoomScopedDatacenterDefinition#roomCode()} and by nothing else.</li>
 * </ol>
 *
 * <p>A model carries no room code, so the pairing is a map lookup on that code: never by position, name,
 * location or size, because rooms are allowed to repeat all of them. Each room keeps its own input mode,
 * granularity and configuration; there is no special case for how many rooms a site has.
 *
 * <h2>What the result is</h2>
 * <p>An unmodifiable view in declaration order with one session per room. Its structure is fixed, while
 * the sessions it holds stay mutable, because they are what a consumer advances. Every call builds new
 * models, sources and sessions, and the factory retains nothing between calls.
 *
 * <h2>Rooms driven by a workbook</h2>
 * <p>A run may come with a {@link SiteDatasetPlan} and the observations it was imported from. Then
 * each room takes its authoritative input from the source its own plan entry names: a recorded
 * series for a replayed room, the seeded generators for a synthetic one. Everything else is
 * identical - one model, one clock, one engine and the same complete composition per room - so a
 * replayed room is not a different kind of session and no second engine is created anywhere.
 * Rooms the plan drives synthetically are built exactly as they are without a plan, from the same
 * seed, so a mixed run reproduces the generated series of a purely generated one.
 *
 * <p>Nothing is read from disk here. The observations arrive already imported and verified, which
 * is what lets a restart rebuild every session without opening a workbook again.
 *
 * <p>Assembling advances nothing: no {@code step()}, no {@code reset()}, no sample read and no history
 * recorded. Every session is returned at tick index {@code 0} with zero elapsed time, and the first
 * advance is the consumer's decision. Coordinating those advances is the work of
 * {@link DatacenterSiteCoordinator}, which owns the sessions this factory returns.
 *
 * @author CPZ
 */
final class DatacenterSiteSessionFactory {

    private final DatacenterSiteFactory modelFactory = new DatacenterSiteFactory();
    private final RoomInputSourceFactory inputSourceFactory = new RoomInputSourceFactory();
    private final WorkloadReadObserver workloadReadObserver;

    /** Assembles unobserved sessions, which is what every normal path uses. */
    DatacenterSiteSessionFactory() {
        this.workloadReadObserver = null;
    }

    /**
     * Assembles sessions whose workload reads are reported to an observer.
     *
     * <p>The sources themselves are still built by {@link RoomInputSourceFactory} and by nothing else,
     * with the same factors, seeds, power split, power cache and thermal modes: the observer is not
     * asked for a source and cannot replace one. Each room's real source is simply wrapped, inside this
     * factory, in an {@link ObservedWorkloadSource} that reports the room and the tick by value and
     * keeps the real source private. Rooms whose mode uses no workload source are left untouched.
     *
     * @param workloadReadObserver observer notified on every effective workload read
     *
     * @throws NullPointerException if {@code workloadReadObserver} is {@code null}
     */
    DatacenterSiteSessionFactory(WorkloadReadObserver workloadReadObserver) {
        this.workloadReadObserver = Objects.requireNonNull(
                workloadReadObserver, "workloadReadObserver cannot be null");
    }

    /**
     * Assembles the sessions of a site.
     *
     * @param site site to assemble, validated as a whole before anything is built
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @return an unmodifiable map in declaration order, keyed by room code, holding one new session
     *         per room, each at tick {@code 0}
     *
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if {@code timeStep} is zero or negative, or if an override names
     *         a room the site does not declare
     * @throws DatacenterConfigValidationException if any room of the site is physically invalid,
     *         carrying the diagnostics of every failing room exactly as the site validator reports them
     * @throws DatacenterBuildException if a room cannot be built or assembled, naming its zero-based
     *         index and its room code and keeping the original failure as the cause
     */
    Map<RoomCode, RoomSimulationSession> create(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy
    ) {
        return create(site, timeStep, seedPolicy, null);
    }

    /**
     * Assembles the sessions of a site whose run replays workbooks.
     *
     * <p>Same assembly in every respect but one: a room the plan replays is given a recorded source
     * over the observations {@code imported} already holds, and a room the plan drives
     * synthetically is given the seeded sources it would have had anyway. The plan must name
     * exactly the rooms the site declares, and every replayed room must have been imported.
     *
     * @param site site to assemble, already carrying the effective modes of the run
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param imported the verified observations of the run, or {@code null} for a run with no plan
     * @return an unmodifiable map in declaration order, holding one new session per room, each at
     *         tick {@code 0}
     *
     * @throws NullPointerException if {@code site}, {@code timeStep} or {@code seedPolicy} is
     *         {@code null}
     * @throws IllegalArgumentException if {@code timeStep} is zero or negative, if an override
     *         names a room the site does not declare, if the plan and the site disagree, or if a
     *         replayed room was not imported
     * @throws DatacenterConfigValidationException if any room of the site is physically invalid
     * @throws DatacenterBuildException if a room cannot be built or assembled
     * @see #create(DatacenterSiteDefinition, Duration, RoomSeedPolicy)
     */
    Map<RoomCode, RoomSimulationSession> create(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetImport imported
    ) {
        return create(site, timeStep, seedPolicy, imported, null);
    }

    /**
     * Assembles the sessions of a site over models that have already been built.
     *
     * <p>The one form a caller uses when it needs the models itself before the sessions exist,
     * which is what importing a run's workbooks requires: the observed identities are checked
     * against the installation, so the installation has to exist first. Handing those very models
     * back here is what keeps a site from being built twice, and what makes the models the
     * importer validated against the <b>same</b> ones the rooms will advance.
     *
     * @param site site to assemble, already carrying the effective modes of the run
     * @param timeStep simulated duration of one step, shared by every room
     * @param seedPolicy policy that resolves the seed of each room
     * @param imported the verified observations of the run, or {@code null} for a run with no plan
     * @param models the models of {@code site}, built and validated by {@link DatacenterSiteFactory},
     *        or {@code null} to build them here
     * @return an unmodifiable map in declaration order, holding one new session per room
     *
     * @throws IllegalArgumentException if {@code models} does not hold one model per declared room
     * @see #create(DatacenterSiteDefinition, Duration, RoomSeedPolicy, SiteDatasetImport)
     */
    Map<RoomCode, RoomSimulationSession> create(
            DatacenterSiteDefinition site,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetImport imported,
            Map<RoomCode, Datacenter> models
    ) {
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        if (timeStep.isZero() || timeStep.isNegative())
            throw new IllegalArgumentException("timeStep must be positive");
        if (imported != null) {
            imported.plan().requireRoomsOf(site);
            // A contradiction between the plan and what was imported is an argument failure of the
            // whole call, not a failure of the room that happens to be visited first.
            for (RoomScopedDatacenterDefinition room : site.rooms())
                if (imported.plan().sourceOf(room.roomCode()).isReplay()
                        && imported.of(room.roomCode()).isEmpty())
                    throw new IllegalArgumentException("room '" + room.roomCode().value()
                            + "' is replayed by this run and was not imported");
        }

        Map<RoomCode, Datacenter> built = models == null ? modelFactory.create(site) : models;
        for (RoomScopedDatacenterDefinition room : site.rooms())
            if (built.get(room.roomCode()) == null)
                throw new IllegalArgumentException("no model was supplied for room '"
                        + room.roomCode().value() + "'");
        seedPolicy.requireOverridesWithin(built.keySet());

        List<RoomScopedDatacenterDefinition> rooms = site.rooms();
        Map<RoomCode, RoomSimulationSession> sessions = new LinkedHashMap<>();
        for (int index = 0; index < rooms.size(); index++) {
            RoomScopedDatacenterDefinition room = rooms.get(index);
            sessions.put(room.roomCode(), assembleRoom(room, built.get(room.roomCode()), index,
                    timeStep, seedPolicy, imported));
        }
        return Collections.unmodifiableMap(sessions);
    }

    /**
     * Returns the sources of one room: recorded when its plan entry replays, generated otherwise.
     *
     * <p>The decision is the plan's alone. A room with no plan, or one the plan drives
     * synthetically, goes through the generated path unchanged, with the same seed it would have
     * had; a replayed room must have been imported, and a plan that says it replays while nothing
     * was imported for it is a contradiction rather than a reason to generate.
     */
    private RoomInputSources sourcesFor(RoomScopedDatacenterDefinition room, Datacenter model,
            RoomSeedPolicy seedPolicy, SiteDatasetImport imported) {
        if (imported == null || !imported.plan().sourceOf(room.roomCode()).isReplay())
            return inputSourceFactory.create(room, model, seedPolicy);
        RoomDatasetImport observations = imported.of(room.roomCode())
                .orElseThrow(() -> new IllegalArgumentException("room '" + room.roomCode().value()
                        + "' is replayed by this run and was not imported"));
        return inputSourceFactory.create(room, observations, imported.plan());
    }

    /**
     * Returns the source a room will read from: the real one, or the real one under observation.
     *
     * <p>Without an observer nothing is wrapped and nothing is paid per sample, which is the normal
     * path. A mode that uses no workload source stays at {@code null}, because there is no read to
     * report.
     */
    private WorkloadSource observed(RoomCode room, WorkloadSource source) {
        if (workloadReadObserver == null || source == null) return source;
        return new ObservedWorkloadSource(room, source, workloadReadObserver);
    }

    /**
     * Assembles one room, adding its position and code to a failure of this stage.
     *
     * <p>The catch covers only this room's own sources and session. A failure that already carries its
     * room context is rethrown untouched instead of being wrapped a second time, and {@link Error} is
     * never caught.
     */
    private RoomSimulationSession assembleRoom(
            RoomScopedDatacenterDefinition room,
            Datacenter model,
            int index,
            Duration timeStep,
            RoomSeedPolicy seedPolicy,
            SiteDatasetImport imported
    ) {
        try {
            RoomInputSources sources = sourcesFor(room, model, seedPolicy, imported);
            return new RoomSimulationSession(room, model, timeStep,
                    observed(room.roomCode(), sources.workloadSource()), sources.serverPowerInputSource());
        } catch (DatacenterBuildException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new DatacenterBuildException("rooms[" + index + "] (room code '" + room.roomCode().value()
                    + "') could not be assembled: " + exception.getMessage(), exception);
        }
    }
}

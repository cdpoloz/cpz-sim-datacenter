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
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        if (timeStep.isZero() || timeStep.isNegative())
            throw new IllegalArgumentException("timeStep must be positive");

        Map<RoomCode, Datacenter> models = modelFactory.create(site);
        seedPolicy.requireOverridesWithin(models.keySet());

        List<RoomScopedDatacenterDefinition> rooms = site.rooms();
        Map<RoomCode, RoomSimulationSession> sessions = new LinkedHashMap<>();
        for (int index = 0; index < rooms.size(); index++) {
            RoomScopedDatacenterDefinition room = rooms.get(index);
            sessions.put(room.roomCode(),
                    assembleRoom(room, models.get(room.roomCode()), index, timeStep, seedPolicy));
        }
        return Collections.unmodifiableMap(sessions);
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
            RoomSeedPolicy seedPolicy
    ) {
        try {
            RoomInputSources sources = inputSourceFactory.create(room, model, seedPolicy);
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

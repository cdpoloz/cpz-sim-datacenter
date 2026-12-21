package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One simulated step of a whole site: a single common tick and the complete detail of every room.
 *
 * <p>This is the structural half of the site snapshot. It answers two questions and nothing else:
 * <em>when</em> the site stood, and <em>what each room looked like</em> at that moment. The per-room
 * detail is the room's own {@link DatacenterSimulationStepSnapshot}, reused as it is, so nothing is
 * recomputed, flattened or summarised here.
 *
 * <p>It also carries the site-wide operational aggregate, {@link SiteOperationalSnapshot}, which is
 * what the site as a whole was doing at that moment: its electricity, its servers and its cooling
 * capacity. The aggregate is not optional and is never a placeholder — it is computed here, from the
 * very captures this snapshot validated and ordered, so a site snapshot either describes a whole site
 * or does not exist.
 *
 * <h2>One way in</h2>
 * <p>{@link #of(DatacenterSiteDefinition, SimulationTick, Map)} is the only way to build one, and it
 * validates everything; the constructor is private and takes already validated state, so there is no
 * second path that could skip a check. What is validated is listed on that method.
 *
 * <p>Nothing of the simulation is retained: not the definition, not a model, a session, a provider, an
 * engine or a history. What stays is the tick and one immutable snapshot per room, which is why a site
 * snapshot keeps describing the step it was taken from however far the simulation runs afterwards, and
 * survives the sessions being rebuilt.
 *
 * <h2>Identity is the key, never the contents</h2>
 * <p>A room's step snapshot carries no {@link RoomCode}: it describes a room without naming one. The
 * key of the map <b>is</b> the identity, and it is the only thing that establishes it. Nothing here
 * infers which room a capture came from by looking at its topology, its rack codes, its locations, the
 * values it holds or the identity of the object, because two rooms are allowed to repeat all of them.
 *
 * <p>The consequence is worth stating plainly: if a caller pairs two captures of the same tick with
 * each other's keys, and both rooms are declared by the site, <b>this type cannot detect it</b>. That
 * is not a gap to be patched by changing what a room publishes; it is why the composition that builds
 * this map must take each capture from the session it keys it by, and from no other.
 *
 * @author CPZ
 */
final class DatacenterSiteSnapshot {

    private final SimulationTick tick;

    /** Unmodifiable view over a map this instance owns, in the declaration order of the site. */
    private final Map<RoomCode, DatacenterSimulationStepSnapshot> rooms;

    /** What the site as a whole was doing, aggregated from exactly the rooms above. */
    private final SiteOperationalSnapshot operational;

    private DatacenterSiteSnapshot(SimulationTick tick, Map<RoomCode, DatacenterSimulationStepSnapshot> rooms,
            SiteOperationalSnapshot operational) {
        this.tick = tick;
        this.rooms = rooms;
        this.operational = operational;
    }

    /**
     * Builds the snapshot of one completed site step, validating it against the site that declared the
     * rooms.
     *
     * <p>Checks run in this order, so the first failure is the most specific one that applies:</p>
     * <ol>
     *   <li>the three arguments are non-null, and the map is not empty;</li>
     *   <li>the tick is a completed one: its index is at least {@code 1}. Index {@code 0} is the origin
     *       of a site, where no step has been taken, and a site snapshot of it would describe nothing;</li>
     *   <li>the tick sits on a fixed-step clock started at zero, which means
     *       {@code elapsedTime == deltaTime × index}. The product is computed with
     *       {@link Duration#multipliedBy(long)}, exact arithmetic over seconds and nanoseconds, and the
     *       two durations are compared as durations. The total is never turned into milliseconds,
     *       nanoseconds in a {@code long} or seconds in a {@code double} for this, because every one of
     *       those either truncates a sub-millisecond step or silently wraps on a long run. An overflow
     *       of that product is reported as an invalid tick instead of being allowed to wrap;</li>
     *   <li>the map holds no null key and no null value;</li>
     *   <li>every room the site declares has a capture, looked up by {@link RoomCode} and by nothing
     *       else, and the map holds no room the site does not declare — checked by code, so a map of
     *       the right size made of the wrong rooms is still rejected;</li>
     *   <li>every capture represents the common tick: same index, and the same elapsed seconds compared
     *       with {@link Double#compare}, with no tolerance and no rounding of its own.</li>
     * </ol>
     *
     * <p>The last check is as far as a room's step snapshot allows: it publishes an index and elapsed
     * seconds, and no {@link Duration} and no step length of its own. A local delta is therefore never
     * inferred here, and no {@code Duration} is rebuilt from a {@code double}. Verifying that a room's
     * <em>clock</em> really landed on the requested tick, delta included, stays where it already is:
     * {@link DatacenterSiteCoordinator}, which asks each session for its tick and compares the whole
     * value before a tick is ever confirmed.
     *
     * <p>The site definition supplies the expected codes and their order, and is read only for that:
     * it is not kept. The map is copied into one this instance owns, in the declaration order of
     * {@link DatacenterSiteDefinition#rooms()}, whatever order it arrived in, and exposed as an
     * unmodifiable view, so later changes to the caller's map never reach the snapshot.
     *
     * <p>Only once every check above has passed is the operational aggregate computed, once, from
     * that ordered copy and from nothing else. No aggregate is ever accepted from the caller, so it
     * cannot describe other rooms, another tick or a set this method never validated; and because it
     * is computed before the instance exists, a refusal from any of the three aggregations means no
     * snapshot is returned at all rather than a partial one.
     *
     * @param site site that declares the rooms, used as the independent reference for codes and order
     * @param tick the completed tick every room shares
     * @param capturesByRoom one capture per declared room, in any order
     * @return the validated snapshot of that site step
     *
     * @throws NullPointerException if an argument is {@code null}, or if the map holds a null key or a
     *         null value
     * @throws IllegalArgumentException if the map is empty, if the tick is not a completed tick of a
     *         fixed-step clock started at zero, if a declared room is missing, if a room that the site
     *         does not declare is present, if a capture does not represent the common tick, or if the
     *         rooms do not aggregate into a coherent site
     * @throws IllegalStateException if a room's own cooling capacity totals are inconsistent
     * @throws ArithmeticException if the server counters of the site overflow a {@code long}
     */
    static DatacenterSiteSnapshot of(
            DatacenterSiteDefinition site,
            SimulationTick tick,
            Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom
    ) {
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(tick, "tick cannot be null");
        Objects.requireNonNull(capturesByRoom, "capturesByRoom cannot be null");
        if (capturesByRoom.isEmpty()) throw new IllegalArgumentException("capturesByRoom cannot be empty");
        requireCompletedSiteTick(tick);
        requireNoNullEntries(capturesByRoom);
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = orderedCopy(site, tick, capturesByRoom);
        return new DatacenterSiteSnapshot(tick, rooms, SiteOperationalSnapshot.of(rooms));
    }

    /**
     * Requires a tick that a site could have confirmed: completed, and on its own fixed-step clock.
     *
     * @throws IllegalArgumentException if the tick is the origin, if it is off the clock, or if the
     *         product that would verify it overflows a {@link Duration}
     */
    private static void requireCompletedSiteTick(SimulationTick tick) {
        if (tick.index() < 1L)
            throw new IllegalArgumentException("site snapshot requires a completed tick: expected an index"
                    + " of at least 1, found " + tick.index());
        Duration expectedElapsed;
        try {
            expectedElapsed = tick.deltaTime().multipliedBy(tick.index());
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("site tick cannot be verified: deltaTime " + tick.deltaTime()
                    + " multiplied by index " + tick.index() + " overflows a Duration", overflow);
        }
        if (!expectedElapsed.equals(tick.elapsedTime()))
            throw new IllegalArgumentException("site tick is not on a fixed-step clock started at zero:"
                    + " expected elapsedTime " + expectedElapsed + " for index " + tick.index()
                    + " and deltaTime " + tick.deltaTime() + ", found " + tick.elapsedTime());
    }

    /**
     * Requires a map whose keys and values are all present, before any of them is used as an identity.
     *
     * @throws NullPointerException if a key or a value is {@code null}
     */
    private static void requireNoNullEntries(Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom) {
        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : capturesByRoom.entrySet()) {
            RoomCode code = Objects.requireNonNull(entry.getKey(), "capturesByRoom cannot contain a null room code");
            Objects.requireNonNull(entry.getValue(),
                    "capturesByRoom['" + code.value() + "'] cannot be null");
        }
    }

    /**
     * Returns the captures of every declared room, in declaration order, as a map this instance owns.
     *
     * @throws IllegalArgumentException if a declared room has no capture, if an undeclared room is
     *         present, or if a capture does not represent {@code tick}
     */
    private static Map<RoomCode, DatacenterSimulationStepSnapshot> orderedCopy(
            DatacenterSiteDefinition site,
            SimulationTick tick,
            Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom
    ) {
        Map<RoomCode, DatacenterSimulationStepSnapshot> ordered = new LinkedHashMap<>();
        for (RoomScopedDatacenterDefinition room : site.rooms()) {
            RoomCode code = room.roomCode();
            DatacenterSimulationStepSnapshot step = capturesByRoom.get(code);
            if (step == null)
                throw new IllegalArgumentException("capturesByRoom is missing room '" + code.value() + "'");
            requireSameTick(code, tick, step);
            ordered.put(code, step);
        }
        for (RoomCode code : capturesByRoom.keySet())
            if (!ordered.containsKey(code))
                throw new IllegalArgumentException("capturesByRoom holds room '" + code.value()
                        + "', which the site does not declare");
        return Collections.unmodifiableMap(ordered);
    }

    /**
     * Requires one room's capture to represent the common tick, as far as that capture states it.
     *
     * @throws IllegalArgumentException if the index or the elapsed seconds differ
     */
    private static void requireSameTick(RoomCode code, SimulationTick tick, DatacenterSimulationStepSnapshot step) {
        if (step.tickIndex() != tick.index())
            throw new IllegalArgumentException("room '" + code.value() + "' captured a different tick:"
                    + " expected index " + tick.index() + ", found " + step.tickIndex());
        if (Double.compare(step.elapsedSeconds(), tick.elapsedSeconds()) != 0)
            throw new IllegalArgumentException("room '" + code.value() + "' captured a different elapsed"
                    + " time: expected " + tick.elapsedSeconds() + " s, found " + step.elapsedSeconds() + " s");
    }

    /**
     * Returns the completed tick every room of this snapshot stood on.
     *
     * @return the common tick, with its elapsed and delta durations intact
     */
    SimulationTick tick() {
        return tick;
    }

    /**
     * Returns one capture per room, keyed by room code and in the declaration order of the site.
     *
     * @return an unmodifiable, ordered view of the rooms of this step
     */
    Map<RoomCode, DatacenterSimulationStepSnapshot> rooms() {
        return rooms;
    }

    /**
     * Returns what the site as a whole was doing at this step.
     *
     * <p>Aggregated from exactly the rooms of {@link #rooms()}, in their declaration order, when this
     * snapshot was built. It is always present: a site snapshot without it cannot be constructed.
     *
     * @return the site-wide electrical, server and cooling aggregate of this step
     */
    SiteOperationalSnapshot operational() {
        return operational;
    }

    /**
     * Finds the capture of one room by its code.
     *
     * @param code room code to look up
     * @return the capture of that room, or empty when this snapshot holds no room with that code
     *
     * @throws NullPointerException if {@code code} is {@code null}
     */
    Optional<DatacenterSimulationStepSnapshot> findRoom(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        return Optional.ofNullable(rooms.get(code));
    }
}

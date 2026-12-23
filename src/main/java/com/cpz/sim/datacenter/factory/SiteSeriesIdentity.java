package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.model.RoomCode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The names a site keeps still for one whole run: who the rooms are, in which order, and which
 * aisles each of them declares.
 *
 * <p>Every series this package builds is keyed by these names, so they are resolved <b>once</b>, when
 * the run starts, and never again from a capture. A capture says what a room measured; it does not
 * say what the site declares, and two rooms are free to reuse the same local codes. The identity is
 * what tells {@code ROOM-01}'s {@code HA01} from {@code ROOM-02}'s {@code HA01}: an aisle code alone
 * is not a key anywhere in this package, only the pair of a room and its aisle is.
 *
 * <h2>What a run is</h2>
 * <p>One identity describes one run. {@link #runId()} discriminates it from every other run of the
 * same site, including the run that a restart replaces: a restart builds a <b>new</b> identity, so
 * rows of the old run can never be mistaken for rows of the new one even when every other name
 * repeats. A caller that needs a reproducible id passes its own; otherwise one is generated.
 *
 * <p>The identity carries no measurement, no snapshot and no session. It is immutable, it is safe to
 * share with a background writer, and it stays valid for the whole run because the site definition
 * and the time step it reads are themselves fixed for the run.
 *
 * @see RoomOperationalRow
 */
final class SiteSeriesIdentity {

    private final String runId;
    private final String siteName;
    private final Duration timeStep;
    private final List<RoomCode> roomCodes;
    private final Map<RoomCode, Integer> ordinalsByRoom;
    private final Map<RoomCode, List<String>> aisleCodesByRoom;

    private SiteSeriesIdentity(
            String runId,
            String siteName,
            Duration timeStep,
            List<RoomCode> roomCodes,
            Map<RoomCode, Integer> ordinalsByRoom,
            Map<RoomCode, List<String>> aisleCodesByRoom
    ) {
        this.runId = runId;
        this.siteName = siteName;
        this.timeStep = timeStep;
        this.roomCodes = roomCodes;
        this.ordinalsByRoom = ordinalsByRoom;
        this.aisleCodesByRoom = aisleCodesByRoom;
    }

    /**
     * Reads the identity of a new run of {@code site}, generating an id for it.
     *
     * @param site     the declaration the run was assembled from
     * @param timeStep the step every room advances with
     * @return the names of that run
     */
    static SiteSeriesIdentity of(DatacenterSiteDefinition site, Duration timeStep) {
        return of(site, timeStep, newRunId());
    }

    /**
     * Reads the identity of a new run of {@code site} under a caller-chosen id.
     *
     * @param site     the declaration the run was assembled from
     * @param timeStep the step every room advances with
     * @param runId    the id that tells this run from every other one
     * @return the names of that run
     * @throws IllegalArgumentException if the site declares an aisle code twice inside one room, or
     *                                  if {@code runId} is blank or holds a control character
     */
    static SiteSeriesIdentity of(DatacenterSiteDefinition site, Duration timeStep, String runId) {
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        requireUsableRunId(runId);
        if (timeStep.isZero() || timeStep.isNegative())
            throw new IllegalArgumentException("timeStep must be positive: " + timeStep);
        List<RoomCode> codes = new ArrayList<>();
        Map<RoomCode, Integer> ordinals = new LinkedHashMap<>();
        Map<RoomCode, List<String>> aisles = new LinkedHashMap<>();
        for (RoomScopedDatacenterDefinition room : site.rooms()) {
            RoomCode code = room.roomCode();
            ordinals.put(code, codes.size());
            codes.add(code);
            aisles.put(code, declaredAisleCodes(code, room));
        }
        return new SiteSeriesIdentity(runId, site.name(), timeStep, List.copyOf(codes),
                Map.copyOf(ordinals), Collections.unmodifiableMap(aisles));
    }

    /**
     * Mints an id for a run nobody named.
     *
     * @return an id no other run of this JVM, or of any other, is expected to carry
     */
    static String newRunId() {
        return "run-" + UUID.randomUUID();
    }

    private static void requireUsableRunId(String runId) {
        Objects.requireNonNull(runId, "runId cannot be null");
        if (runId.isBlank()) throw new IllegalArgumentException("runId cannot be blank");
        for (int index = 0; index < runId.length(); index++)
            if (Character.isISOControl(runId.charAt(index)))
                throw new IllegalArgumentException("runId cannot hold a control character: index " + index);
    }

    private static List<String> declaredAisleCodes(RoomCode code, RoomScopedDatacenterDefinition room) {
        List<HotAisleDefinition> declared = room.definition().layout().hotAisles();
        if (declared == null) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        for (HotAisleDefinition aisle : declared) {
            String aisleCode = aisle.code();
            if (aisleCode == null || aisleCode.isBlank())
                throw new IllegalArgumentException("room '" + code.value() + "' declares an aisle without"
                        + " a code");
            if (!seen.add(aisleCode))
                throw new IllegalArgumentException("room '" + code.value() + "' declares the aisle code '"
                        + aisleCode + "' twice, and the two would share one key");
        }
        return List.copyOf(seen);
    }

    /**
     * @return the id that tells this run from every other one
     */
    String runId() {
        return runId;
    }

    /**
     * @return the name the site declaration carries
     */
    String siteName() {
        return siteName;
    }

    /**
     * @return the step every room of the run advances with
     */
    Duration timeStep() {
        return timeStep;
    }

    /**
     * @return the rooms of the run, in the order the site declares them
     */
    List<RoomCode> roomCodes() {
        return roomCodes;
    }

    /**
     * @return how many rooms the run has
     */
    int roomCount() {
        return roomCodes.size();
    }

    /**
     * Tells whether this run has a room under that code.
     *
     * @param code the code to look for
     * @return {@code true} when the site declares it
     */
    boolean declares(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        return ordinalsByRoom.containsKey(code);
    }

    /**
     * The position of a room in the declared order.
     *
     * @param code the room to place
     * @return its zero-based position, empty when the run has no such room
     */
    Optional<Integer> findOrdinal(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        return Optional.ofNullable(ordinalsByRoom.get(code));
    }

    /**
     * The aisles a room declares, in declaration order.
     *
     * @param code the room to read
     * @return its aisle codes, empty when the run has no such room. A declared room with no aisle
     *         answers an empty list, which is not the same answer as an unknown room.
     */
    Optional<List<String>> findAisleCodes(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        return Optional.ofNullable(aisleCodesByRoom.get(code));
    }

    /**
     * The aisles a declared room has.
     *
     * @param code the room to read
     * @return its aisle codes, in declaration order, possibly empty
     * @throws IllegalArgumentException if the run has no such room
     */
    List<String> aisleCodes(RoomCode code) {
        return findAisleCodes(code).orElseThrow(() -> new IllegalArgumentException("this run has no room '"
                + code.value() + "'; it has " + roomCodes.stream().map(RoomCode::value).toList()));
    }
}

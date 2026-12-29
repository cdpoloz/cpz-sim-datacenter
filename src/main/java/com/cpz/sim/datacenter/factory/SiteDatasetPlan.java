package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * How one run of a site is reproduced: the common clock and the source of every room.
 *
 * <p>A plan is <b>not</b> part of the physical configuration. The JSON says what a site is made of;
 * this says how one particular run of it is driven, and the two are written, carried and validated
 * separately. A site can be advanced with no plan at all, exactly as before, and nothing here
 * changes that route.
 *
 * <h2>What it holds, and what it refuses to hold</h2>
 * <p>Only values: an instant, a count, a duration, room codes, file paths, declared identifiers and
 * the effective mode of each room. No model, no session, no engine, no live collection and no open
 * file. The map of sources is unmodifiable and in declaration order, and the list it was built from
 * is copied, so a caller that keeps and later edits its own collection changes nothing here.
 *
 * <h2>The common grid</h2>
 * <p>Every room is asked for the same instants. For {@code k} from {@code 1} to {@code points}, the
 * query is {@code startUtc + (k-1) * step}, which is what {@link #queryAt(int)} returns. The step is
 * the simulated duration of one tick and is shared by the whole site; it is never adjusted to the
 * nominal sampling cadence a workbook happens to declare, because the grid is a decision of the run
 * and the cadence is a property of the data. {@code points} is bounded by {@link #MAX_POINTS}, and
 * the whole range is checked for representability before anything else is accepted.
 *
 * <h2>Correspondence with the site</h2>
 * <p>A plan names rooms; a site declares them. {@link #effectiveSite(DatacenterSiteDefinition)}
 * requires the two sets to agree <b>exactly</b>: every declared room has one source and no source
 * names a room the site does not declare. Codes are compared as they are written, so case and
 * whitespace matter, as they do everywhere else a {@link RoomCode} is used. Duplicates are caught
 * while the plan is being built, from the ordered list it is built out of, because a map would have
 * silently kept the last one.
 *
 * <h2>The effective definition</h2>
 * <p>{@link #effectiveSite(DatacenterSiteDefinition)} returns a <b>copy</b> of the site in which
 * each room carries the mode its source declares. The supplied definition is never modified, and
 * only the mode is substituted: both granularities stay as the room declares them. A
 * {@code POWER_DRIVEN} replay over a room whose power granularity is {@code RACK} is therefore
 * refused rather than converted, and thermal replay is refused by {@link ReplayRoomSource}
 * itself. Building the copy runs no engine, opens no workbook and touches no history.
 *
 * @param startUtc the first instant every room is asked for
 * @param points how many instants the run has, {@code 1..}{@value #MAX_POINTS}
 * @param step the simulated duration of one tick, shared by the whole site
 * @param sourcesByRoom the source of every room, unmodifiable and in the order declared
 *
 * @author CPZ
 */
record SiteDatasetPlan(
        Instant startUtc,
        int points,
        Duration step,
        Map<RoomCode, RoomDatasetSource> sourcesByRoom
) {

    /** The largest number of instants one run may ask for. */
    static final int MAX_POINTS = 1000;

    /**
     * One room of a plan, before the sources are keyed by code.
     *
     * <p>The ordered list of these is what a plan is built from, so that a repeated room is a
     * failure rather than a silent replacement.
     *
     * @param room the room this source belongs to, used exactly as written
     * @param source where that room takes its inputs from
     *
     * @author CPZ
     */
    record RoomEntry(RoomCode room, RoomDatasetSource source) {

        /**
         * @throws NullPointerException if either component is {@code null}
         */
        RoomEntry {
            Objects.requireNonNull(room, "room cannot be null");
            Objects.requireNonNull(source, "source cannot be null");
        }
    }

    /**
     * Checks the grid and keeps the sources as an unmodifiable, ordered view.
     *
     * <p>Prefer {@link #of(Instant, int, Duration, List)}: it is the form that can tell a repeated
     * room from a replaced one. This constructor accepts a map, so by the time it sees one the
     * duplicate is already gone.
     *
     * @throws NullPointerException if {@code startUtc}, {@code step} or {@code sourcesByRoom} is
     *         {@code null}, or if the map holds a {@code null} key or value
     * @throws IllegalArgumentException if {@code points} is outside {@code 1..}{@value #MAX_POINTS},
     *         if {@code step} is zero or negative, if the plan names no room, or if the range the
     *         grid spans cannot be represented
     */
    SiteDatasetPlan {
        Objects.requireNonNull(startUtc, "startUtc cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        Objects.requireNonNull(sourcesByRoom, "sourcesByRoom cannot be null");
        if (points < 1 || points > MAX_POINTS)
            throw new IllegalArgumentException("points must be 1.." + MAX_POINTS + ", not " + points);
        if (step.isZero() || step.isNegative())
            throw new IllegalArgumentException("step must be positive");
        Map<RoomCode, RoomDatasetSource> copy = new LinkedHashMap<>();
        for (Map.Entry<RoomCode, RoomDatasetSource> entry : sourcesByRoom.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "sourcesByRoom cannot contain a null room code");
            Objects.requireNonNull(entry.getValue(), "sourcesByRoom cannot contain a null source");
            copy.put(entry.getKey(), entry.getValue());
        }
        if (copy.isEmpty()) throw new IllegalArgumentException("a plan must name at least one room");
        try {
            startUtc.minus(step);
            startUtc.plus(step.multipliedBy(points - 1L));
            step.multipliedBy(points);
        } catch (DateTimeException | ArithmeticException unrepresentable) {
            throw new IllegalArgumentException("the replay range cannot be represented: start "
                    + startUtc + ", " + points + " points of " + step, unrepresentable);
        }
        sourcesByRoom = Collections.unmodifiableMap(copy);
    }

    /**
     * Writes a plan from the ordered rooms of a run.
     *
     * <p>The list is read once, in order, and a room that appears twice stops the plan right there,
     * naming the code and both positions. That check has to happen here: a map keyed by room code
     * cannot tell a run that named one room twice from a run that named it once.
     *
     * @param startUtc the first instant every room is asked for
     * @param points how many instants the run has
     * @param step the simulated duration of one tick
     * @param rooms the rooms of the run, in the order they are declared
     * @return the plan
     *
     * @throws NullPointerException if any argument is {@code null}, or if {@code rooms} holds a
     *         {@code null} entry
     * @throws IllegalArgumentException if a room is named twice, or for any reason the canonical
     *         constructor rejects
     */
    static SiteDatasetPlan of(Instant startUtc, int points, Duration step, List<RoomEntry> rooms) {
        Objects.requireNonNull(rooms, "rooms cannot be null");
        List<RoomEntry> declared = new ArrayList<>(rooms);
        Map<RoomCode, RoomDatasetSource> sources = new LinkedHashMap<>();
        Map<RoomCode, Integer> firstSeen = new LinkedHashMap<>();
        for (int index = 0; index < declared.size(); index++) {
            RoomEntry entry = declared.get(index);
            Objects.requireNonNull(entry, "rooms[" + index + "] cannot be null");
            Integer earlier = firstSeen.putIfAbsent(entry.room(), index);
            if (earlier != null)
                throw new IllegalArgumentException("rooms[" + index + "] repeats room code '"
                        + entry.room().value() + "', already named by rooms[" + earlier + "]");
            sources.put(entry.room(), entry.source());
        }
        return new SiteDatasetPlan(startUtc, points, step, sources);
    }

    /**
     * The instant the whole site is asked for at one point of the grid.
     *
     * @param point the point, from {@code 1} to {@link #points()}
     * @return {@code startUtc + (point - 1) * step}
     *
     * @throws IllegalArgumentException if {@code point} is outside {@code 1..points}
     */
    Instant queryAt(int point) {
        if (point < 1 || point > points)
            throw new IllegalArgumentException("point must be 1.." + points + ", not " + point);
        return startUtc.plus(step.multipliedBy(point - 1L));
    }

    /**
     * The codes this plan names, in the order it names them.
     *
     * @return an unmodifiable, ordered view of the planned rooms
     */
    Set<RoomCode> roomCodes() {
        return sourcesByRoom.keySet();
    }

    /**
     * The source of one room.
     *
     * @param room the room to read
     * @return its source
     *
     * @throws IllegalArgumentException if this plan does not name that room
     */
    RoomDatasetSource sourceOf(RoomCode room) {
        RoomDatasetSource source = sourcesByRoom.get(Objects.requireNonNull(room, "room cannot be null"));
        if (source == null)
            throw new IllegalArgumentException("this plan does not name room '" + room.value() + "'");
        return source;
    }

    /**
     * Whether any room of this run is driven by a workbook.
     *
     * @return {@code true} when at least one source is a {@link ReplayRoomSource}
     */
    boolean hasReplay() {
        return sourcesByRoom.values().stream().anyMatch(RoomDatasetSource::isReplay);
    }

    /**
     * The site this run actually assembles: the declaration, with each room's effective mode.
     *
     * <p>Checks the whole agreement first - the rooms, then the modes - and only then builds. The
     * supplied definition is left exactly as it was: every room is rebuilt as a new value carrying
     * the mode its source declares and the granularities, layout, models, servers, cooling, thermal
     * and health sections it already had. A room whose effective mode is the one it already
     * declares is still rebuilt, so the returned site is a value of its own and never shares a
     * definition instance with the argument.
     *
     * <p>Nothing is executed here: no engine, no source, no workbook and no history.
     *
     * @param site the declaration this run is written against
     * @return a copy of {@code site} carrying the effective modes of this plan
     *
     * @throws NullPointerException if {@code site} is {@code null}
     * @throws IllegalArgumentException if the plan and the site do not name exactly the same rooms,
     *         or if a room's effective mode is incompatible with what that room declares
     */
    DatacenterSiteDefinition effectiveSite(DatacenterSiteDefinition site) {
        requireRoomsOf(site);
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>(site.rooms().size());
        for (RoomScopedDatacenterDefinition room : site.rooms()) {
            RoomDatasetSource source = sourcesByRoom.get(room.roomCode());
            requireCompatible(room, source);
            rooms.add(new RoomScopedDatacenterDefinition(withMode(room.definition(), source.mode())));
        }
        return new DatacenterSiteDefinition(site.name(), rooms);
    }

    /**
     * Requires this plan and a site to name exactly the same rooms.
     *
     * <p>Reports both halves of the disagreement in one failure and in a deterministic order: the
     * rooms the site declares and the plan leaves without a source, and the rooms the plan names
     * and the site does not declare. Neither half is guessed at: a missing source is never filled
     * in with a default and an unknown room is never dropped.
     *
     * @param site the declaration to check against
     *
     * @throws NullPointerException if {@code site} is {@code null}
     * @throws IllegalArgumentException if the two do not agree
     */
    void requireRoomsOf(DatacenterSiteDefinition site) {
        Objects.requireNonNull(site, "site cannot be null");
        Set<RoomCode> declared = new LinkedHashSet<>();
        for (RoomScopedDatacenterDefinition room : site.rooms()) declared.add(room.roomCode());
        List<String> missing = declared.stream()
                .filter(room -> !sourcesByRoom.containsKey(room))
                .map(RoomCode::value)
                .sorted()
                .toList();
        List<String> unknown = sourcesByRoom.keySet().stream()
                .filter(room -> !declared.contains(room))
                .map(RoomCode::value)
                .sorted()
                .toList();
        if (missing.isEmpty() && unknown.isEmpty()) return;
        StringBuilder failure = new StringBuilder("the plan does not match the rooms the site declares");
        if (!missing.isEmpty())
            failure.append("; no source for: ").append(String.join(", ", missing));
        if (!unknown.isEmpty())
            failure.append("; the site declares no room: ").append(String.join(", ", unknown));
        throw new IllegalArgumentException(failure.toString());
    }

    /**
     * Requires one room's effective mode to be something that room can actually run.
     *
     * <p>The only rule beyond what {@link RoomDatasetSource} already enforces is the one the
     * granularity imposes: replaying {@code ServerSamples} as power needs the room to take power
     * per server. A room that declares {@code RACK} power is refused here, with both values named,
     * rather than being handed a converted granularity it never asked for.
     */
    private static void requireCompatible(RoomScopedDatacenterDefinition room, RoomDatasetSource source) {
        if (!source.isReplay() || source.mode() != DatacenterDataInputMode.POWER_DRIVEN) return;
        PowerInputGranularity granularity = room.definition().powerInputGranularity();
        if (granularity == PowerInputGranularity.SERVER) return;
        throw new IllegalArgumentException("room '" + room.roomCode().value() + "' declares "
                + granularity + " power granularity, and a POWER_DRIVEN replay of ServerSamples"
                + " requires SERVER; the granularity is not converted");
    }

    /** Returns the same definition with one mode substituted and everything else untouched. */
    private static DatacenterDefinition withMode(DatacenterDefinition definition,
            DatacenterDataInputMode mode) {
        return new DatacenterDefinition(
                definition.name(),
                definition.layout(),
                definition.serverModels(),
                definition.servers(),
                definition.temperature(),
                definition.health(),
                definition.cooling(),
                mode,
                definition.powerInputGranularity(),
                definition.temperatureInputGranularity(),
                definition.roomAirTemperature(),
                definition.rackCooling(),
                definition.alertPolicy());
    }
}

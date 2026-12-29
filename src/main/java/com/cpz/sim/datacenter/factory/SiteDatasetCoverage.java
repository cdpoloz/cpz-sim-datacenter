package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether the imported observations can answer every instant the run will ask for.
 *
 * <p>Importing says the workbooks are sound. This says they are <b>enough</b>: that for every point
 * of the grid and every installed server of every replayed room there is an observation at or
 * before that instant whose age is still under that room's retention, and that the instant is
 * inside the coverage the dataset declares. The two questions are separate because a perfectly
 * valid workbook can simply not reach far enough.
 *
 * <h2>Three clocks, kept apart</h2>
 * <ul>
 *   <li>the <b>absolute instant</b> of the grid, {@code startUtc + (k-1)·step}, which is the only
 *       thing a workbook is ever asked for;</li>
 *   <li>the <b>engine time</b> of the site, which is {@code k·step} of elapsed simulated time and
 *       belongs to the clock, not to the data;</li>
 *   <li>the <b>origin of each workbook</b>, the earliest instant it happens to carry, which differs
 *       from room to room and is never used to shift a query.</li>
 * </ul>
 * <p>Nothing here converts one into another. A room whose series starts later than another's is
 * asked for exactly the same instants, and a run that starts late simply asks for later ones; the
 * nominal sampling cadence a workbook declares and the order its rows happen to be in take no part
 * in any of it.
 *
 * <h2>Checked whole, before anything runs</h2>
 * <p>{@link #requireAll()} walks the grid point by point and, inside each point, every replayed
 * room in the order the plan names them. A room that cannot answer stops the whole check, whichever
 * room it is: an unusable instant in the <em>last</em> room of the site is found before the first
 * room has been built, let alone advanced. {@link #require(int)} is the same check for one point,
 * meant to run just before that tick's first engine does.
 *
 * <p>Both only <b>read</b>. They select observations through the same bounded sample-and-hold the
 * run itself will use, which is stateless, so checking consumes no source, advances no clock, moves
 * no generator and leaves nothing behind. Nor is anything stored: the selected rows are discarded
 * as they are checked, so the cost of verifying {@code N} points is not {@code N} copies of every
 * server's data.
 *
 * @author CPZ
 */
final class SiteDatasetCoverage {

    private final SiteDatasetImport imported;

    /** The installed servers of each replayed room, in a fixed order, resolved once. */
    private final Map<RoomCode, List<ServerLocation>> serversByRoom;

    private SiteDatasetCoverage(SiteDatasetImport imported,
            Map<RoomCode, List<ServerLocation>> serversByRoom) {
        this.imported = imported;
        this.serversByRoom = serversByRoom;
    }

    /**
     * Binds the imported observations of a run to the rooms that will read them.
     *
     * <p>Every installed server counts, {@code OFFLINE} ones included: a room whose observation of
     * a stopped server is missing is a room with an incomplete series, whatever the simulation
     * would have done with that value.
     *
     * @param imported what the run read from disk
     * @param models the built model of each room
     * @return the coverage check of that run
     *
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalArgumentException if an imported room has no model
     */
    static SiteDatasetCoverage of(SiteDatasetImport imported, Map<RoomCode, Datacenter> models) {
        Objects.requireNonNull(imported, "imported cannot be null");
        Objects.requireNonNull(models, "models cannot be null");
        Map<RoomCode, List<ServerLocation>> servers = new LinkedHashMap<>();
        for (RoomCode room : imported.roomsByCode().keySet()) {
            Datacenter model = models.get(room);
            if (model == null)
                throw new IllegalArgumentException("no model was supplied for replayed room '"
                        + room.value() + "'");
            servers.put(room, model.getServers().stream()
                    .map(Server::getLocation)
                    .sorted(Comparator.comparing(ServerLocation::code))
                    .toList());
        }
        return new SiteDatasetCoverage(imported, Collections.unmodifiableMap(servers));
    }

    /**
     * Requires every point of the grid to be answerable by every replayed room.
     *
     * <p>Points are walked in order, so the failure reported is the earliest one the run would have
     * met, and within a point the rooms are walked in the order the plan names them.
     *
     * @throws SiteDatasetAvailabilityException on the first instant a room cannot answer
     */
    void requireAll() {
        for (int point = 1; point <= imported.plan().points(); point++)
            check(point, SiteDatasetAvailabilityPhase.PREPARATION);
    }

    /**
     * Requires one point of the grid to be answerable by every replayed room.
     *
     * @param point the point, from {@code 1} to the run's point count
     *
     * @throws IllegalArgumentException if {@code point} is outside the grid
     * @throws SiteDatasetAvailabilityException if a room cannot answer it
     */
    void require(int point) {
        check(point, SiteDatasetAvailabilityPhase.TICK);
    }

    /**
     * The observation one room's server is to be given at one point, selected and not consumed.
     *
     * @param room the room to read
     * @param server the installed server to read
     * @param point the point of the grid
     * @return the source row the bounded selection chooses
     *
     * @throws IllegalArgumentException if the run does not replay that room, or if {@code point} is
     *         outside the grid
     * @throws SiteDatasetAvailabilityException if there is no usable observation
     */
    DatasetRow observationAt(RoomCode room, ServerLocation server, int point) {
        RoomDatasetImport source = imported.of(room).orElseThrow(() -> new IllegalArgumentException(
                "this run does not replay room '" + Objects.requireNonNull(room, "room").value() + "'"));
        return select(source, server, point, imported.plan().queryAt(point),
                SiteDatasetAvailabilityPhase.TICK);
    }

    /**
     * The absolute instant one point of the grid names.
     *
     * <p>The same value every room of the site is asked for, taken from the plan and from nothing
     * else: not from an engine's elapsed time and not from where a workbook happens to start.
     *
     * @param point the point, from {@code 1} to the run's point count
     * @return the instant that point names
     *
     * @throws IllegalArgumentException if {@code point} is outside the grid
     */
    Instant queryAt(int point) {
        return imported.plan().queryAt(point);
    }

    /**
     * How many observations {@link #requireAll()} verifies.
     *
     * @return the points of the grid times the installed servers of every replayed room
     */
    long observationCount() {
        long servers = serversByRoom.values().stream().mapToLong(List::size).sum();
        return servers * imported.plan().points();
    }

    /**
     * The rooms this check covers.
     *
     * @return the replayed rooms, in the order the plan names them
     */
    List<RoomCode> rooms() {
        return List.copyOf(serversByRoom.keySet());
    }

    private void check(int point, SiteDatasetAvailabilityPhase phase) {
        Instant requested = imported.plan().queryAt(point);
        for (Map.Entry<RoomCode, List<ServerLocation>> entry : serversByRoom.entrySet()) {
            RoomDatasetImport source = imported.of(entry.getKey()).orElseThrow();
            for (ServerLocation server : entry.getValue())
                select(source, server, point, requested, phase);
        }
    }

    /**
     * Selects one observation, turning whatever the selection refuses into a full diagnosis.
     *
     * <p>Shared with the sources the rooms actually read from, so that a check and a read agree by
     * construction: the same selection, the same instant and the same diagnosis.
     *
     * @param source the imported observations of one room
     * @param server the installed server to read
     * @param point the point of the grid
     * @param requested the absolute instant that point names
     * @param phase whether the whole interval or one tick is being answered
     * @return the source row the bounded selection chooses
     *
     * @throws SiteDatasetAvailabilityException if there is no usable observation
     */
    static DatasetRow select(RoomDatasetImport source, ServerLocation server, int point,
            Instant requested, SiteDatasetAvailabilityPhase phase) {
        try {
            return source.replay().observationAt(server, requested);
        } catch (RuntimeException unavailable) {
            throw new SiteDatasetAvailabilityException(new SiteDatasetAvailabilityFailure(
                    phase, source.room(), server, point, requested, source.authoritativeMetric(),
                    source.workbook(), source.binding().datasetId(), source.maximumHold(),
                    source.datasetOrigin(), unavailable.getClass(), messageOf(unavailable)),
                    unavailable);
        }
    }

    /** Reads a cause's message once, and treats a cause that cannot produce one as having none. */
    private static Optional<String> messageOf(RuntimeException cause) {
        try {
            return Optional.ofNullable(cause.getMessage());
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}

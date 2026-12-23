package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ColumnOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * The two windows of one run, and the questions they can answer.
 *
 * <p>A store belongs to exactly one run and to exactly one owner. It is not thread-safe, it starts
 * no thread, it touches no file and it never reaches back into a session, an engine or a model:
 * everything it holds was handed to it, already immutable, by the thread that owns it.
 *
 * <h2>Recording in two moves</h2>
 * <p>{@link #prepare(DatacenterSiteSnapshot)} does all the work that can fail - it checks the
 * publication belongs to this run and to a newer tick than the last one recorded, projects the
 * reduced point, and grows the windows if the next entry would need room. It changes nothing a
 * reader can see. {@link #commit()} then writes the prepared entry into both windows, evicting the
 * oldest when they are full, and that second move <b>cannot fail</b>: it allocates nothing,
 * projects nothing and validates nothing.
 *
 * <p>So a refused tick leaves the history exactly as it was, down to the entries that <b>would</b>
 * have been evicted had it been accepted. {@link #discardPrepared()} drops a prepared entry the
 * owner decided not to confirm.
 *
 * <h2>What each window answers</h2>
 * <p>The reduced window holds {@link SiteSeriesPoint}s: site, rooms and aisles, numbers only, and
 * it never holds a publication. The full window holds the publications themselves, shared with
 * whoever else is holding them - the store copies nothing and owns nothing exclusively. Columns,
 * racks and servers exist only there, so a question about them is answered from the full window or
 * not at all; it is never answered with the reduced figures under a detailed name.
 *
 * <h2>Cost</h2>
 * <p>Both windows are ring buffers over an array that grows towards its bound and stops. Recording
 * a tick is constant work and constant memory whatever the length of the history. Finding where an
 * interval starts is a binary search, and a page then walks at most as many retained ticks as it
 * was allowed samples, so no question - not even one about a year - costs more than one page.
 *
 * <h2>Eviction and whoever is still holding something</h2>
 * <p>Evicting drops this store's reference and nothing else. Every point, row and publication it
 * ever handed out stays valid and unchanged for as long as its holder keeps it; nothing is
 * recycled, reset or mutated in place.
 *
 * <h2>Who may do what</h2>
 * <p>The reading half of this class is declared by {@link SiteHistoryView}, which the coordinator
 * hands out instead of the store itself. Those methods carry {@code public} only because a Java
 * interface requires it; {@code SiteHistoryView} is package-private, so nothing outside this
 * package can name them, let alone call them. Recording, discarding and clearing are not on the
 * view at all, and stay with the owner.
 *
 * @see SiteHistoryPolicy
 * @see SiteHistoryPage
 * @see SiteHistoryView
 */
final class SiteHistoryStore implements SiteHistoryView {

    private final SiteSeriesIdentity identity;
    private final SiteHistoryPolicy policy;
    private final Ring<DatacenterSiteSnapshot> fullWindow;
    private final Ring<SiteSeriesPoint> reducedWindow;
    private long lastRecordedTickIndex;
    private Prepared prepared;

    /**
     * Opens an empty history for one run.
     *
     * @param identity the names of the run whose ticks this store will hold
     * @param policy   how much of it to keep
     */
    SiteHistoryStore(SiteSeriesIdentity identity, SiteHistoryPolicy policy) {
        this.identity = Objects.requireNonNull(identity, "identity cannot be null");
        this.policy = Objects.requireNonNull(policy, "policy cannot be null");
        this.fullWindow = new Ring<>(policy.fullWindowTicks());
        this.reducedWindow = new Ring<>(policy.reducedWindowTicks());
    }

    /**
     * @return the names of the run this store holds
     */
    @Override
    public SiteSeriesIdentity identity() {
        return identity;
    }

    /**
     * @return how much of the run this store keeps
     */
    @Override
    public SiteHistoryPolicy policy() {
        return policy;
    }

    // Recording

    /**
     * Does everything that can fail before anything becomes visible.
     *
     * @param snapshot the publication of a confirmed tick of this run
     * @return the reduced point that was projected from it, which is what the window will hold
     * @throws IllegalStateException    if an entry is already prepared and neither committed nor
     *                                  discarded
     * @throws IllegalArgumentException if the publication belongs to another run, or to a tick
     *                                  this store has already recorded or has gone past
     */
    SiteSeriesPoint prepare(DatacenterSiteSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot cannot be null");
        if (prepared != null)
            throw new IllegalStateException("tick " + prepared.point().tickIndex() + " is already"
                    + " prepared and was neither committed nor discarded");
        long tickIndex = snapshot.tick().index();
        if (tickIndex <= lastRecordedTickIndex)
            throw new IllegalArgumentException("a history only moves forward: the last recorded tick"
                    + " is " + lastRecordedTickIndex + " and this publication carries " + tickIndex);
        SiteSeriesPoint point = SiteSeriesProjection.project(identity, snapshot);
        fullWindow.reserve();
        reducedWindow.reserve();
        prepared = new Prepared(snapshot, point);
        return point;
    }

    /**
     * Makes the prepared entry visible. Allocates nothing, validates nothing and cannot fail.
     *
     * @return the tick that is now the newest the store holds
     * @throws IllegalStateException if nothing was prepared
     */
    long commit() {
        if (prepared == null)
            throw new IllegalStateException("nothing was prepared, so there is nothing to commit");
        Prepared entry = prepared;
        prepared = null;
        fullWindow.add(entry.snapshot());
        reducedWindow.add(entry.point());
        lastRecordedTickIndex = entry.point().tickIndex();
        return lastRecordedTickIndex;
    }

    /**
     * Drops a prepared entry the owner decided not to confirm. Leaves the windows untouched.
     *
     * @return whether there was anything to drop
     */
    boolean discardPrepared() {
        boolean had = prepared != null;
        prepared = null;
        return had;
    }

    /**
     * @return whether an entry is waiting to be committed
     */
    boolean hasPrepared() {
        return prepared != null;
    }

    /**
     * Forgets everything, prepared or committed. Used when a run ends and another begins.
     */
    void clear() {
        prepared = null;
        fullWindow.clear();
        reducedWindow.clear();
        lastRecordedTickIndex = 0L;
    }

    // What the windows hold

    /**
     * @return the newest tick recorded, 0 when nothing has been
     */
    @Override
    public long lastRecordedTickIndex() {
        return lastRecordedTickIndex;
    }

    /**
     * @return how many reduced points are held
     */
    @Override
    public int reducedSize() {
        return reducedWindow.size();
    }

    /**
     * @return how many whole publications are held
     */
    @Override
    public int fullSize() {
        return fullWindow.size();
    }

    /**
     * @return the oldest tick the reduced window holds, empty when it holds nothing
     */
    @Override
    public OptionalLong oldestReducedTickIndex() {
        return reducedWindow.isEmpty()
                ? OptionalLong.empty()
                : OptionalLong.of(reducedWindow.get(0).tickIndex());
    }

    /**
     * @return the oldest tick the full window holds, empty when it holds nothing
     */
    @Override
    public OptionalLong oldestFullTickIndex() {
        return fullWindow.isEmpty()
                ? OptionalLong.empty()
                : OptionalLong.of(fullWindow.get(0).tick().index());
    }

    /**
     * The reduced point of one tick.
     *
     * @param tickIndex the tick to read
     * @return it, empty when the reduced window no longer holds that tick
     */
    @Override
    public Optional<SiteSeriesPoint> findPoint(long tickIndex) {
        int index = lowerBound(reducedWindow, point -> point.tickIndex(), tickIndex);
        if (index >= reducedWindow.size()) return Optional.empty();
        SiteSeriesPoint point = reducedWindow.get(index);
        return point.tickIndex() == tickIndex ? Optional.of(point) : Optional.empty();
    }

    /**
     * The whole publication of one tick.
     *
     * @param tickIndex the tick to read
     * @return it, empty when the full window no longer holds that tick
     */
    @Override
    public Optional<DatacenterSiteSnapshot> findSnapshot(long tickIndex) {
        int index = lowerBound(fullWindow, snapshot -> snapshot.tick().index(), tickIndex);
        if (index >= fullWindow.size()) return Optional.empty();
        DatacenterSiteSnapshot snapshot = fullWindow.get(index);
        return snapshot.tick().index() == tickIndex ? Optional.of(snapshot) : Optional.empty();
    }

    // Queries, D16

    /**
     * What the whole site measured over an interval.
     *
     * @param query the interval and the page size
     * @return one sample per retained tick of the interval
     */
    @Override
    public SiteHistoryPage<SiteOperationalRow> siteSeries(SiteHistoryQuery query) {
        return reducedPage(SiteHistoryDetail.SITE, query, true,
                point -> Optional.of(point.site()));
    }

    /**
     * What one room measured over an interval.
     *
     * @param room  the room to read
     * @param query the interval and the page size
     * @return one sample per retained tick of the interval
     */
    @Override
    public SiteHistoryPage<RoomOperationalRow> roomSeries(RoomCode room, SiteHistoryQuery query) {
        Objects.requireNonNull(room, "room cannot be null");
        return reducedPage(SiteHistoryDetail.ROOM, query, identity.declares(room),
                point -> point.findRoom(room));
    }

    /**
     * What one aisle of one room measured over an interval.
     *
     * @param room      the room the aisle belongs to
     * @param aisleCode its code inside that room
     * @param query     the interval and the page size
     * @return one sample per retained tick that published that aisle. A tick whose capture carried
     *         no group for the aisle has no sample, which says its detail was unavailable then.
     */
    @Override
    public SiteHistoryPage<AisleOperationalRow> aisleSeries(RoomCode room, String aisleCode,
            SiteHistoryQuery query) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(aisleCode, "aisleCode cannot be null");
        boolean known = identity.findAisleCodes(room).map(codes -> codes.contains(aisleCode))
                .orElse(false);
        return reducedPage(SiteHistoryDetail.AISLE, query, known, point -> point.aisles(room).stream()
                .filter(row -> aisleCode.equals(row.aisleCode())).findFirst());
    }

    /**
     * What one column of one room measured over an interval, from the retained publications.
     *
     * @param room   the room the column belongs to
     * @param column its code inside that room
     * @param query  the interval and the page size
     * @return one sample per retained publication of the interval that carries that column
     */
    @Override
    public SiteHistoryPage<ColumnOperationalSnapshot> columnSeries(RoomCode room, String column,
            SiteHistoryQuery query) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(column, "column cannot be null");
        return fullPage(SiteHistoryDetail.COLUMN, query, room,
                step -> step.operationalSnapshot().findColumn(column));
    }

    /**
     * What one rack of one room measured over an interval, from the retained publications.
     *
     * @param room     the room the rack belongs to
     * @param location its column and code inside that room
     * @param query    the interval and the page size
     * @return one sample per retained publication of the interval that carries that rack
     */
    @Override
    public SiteHistoryPage<RackOperationalSnapshot> rackSeries(RoomCode room, RackLocation location,
            SiteHistoryQuery query) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(location, "location cannot be null");
        return fullPage(SiteHistoryDetail.RACK, query, room,
                step -> step.operationalSnapshot().findRack(location));
    }

    /**
     * Everything the retained publications say about one server over an interval.
     *
     * @param room     the room the server stands in
     * @param location its column, rack and slot inside that room
     * @param query    the interval and the page size
     * @return one sample per retained publication of the interval that carries that server
     */
    @Override
    public SiteHistoryPage<ServerDetailSample> serverSeries(RoomCode room, ServerLocation location,
            SiteHistoryQuery query) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(location, "location cannot be null");
        return fullPage(SiteHistoryDetail.SERVER, query, room, step -> findServer(step, location));
    }

    // Paging

    private <T> SiteHistoryPage<T> reducedPage(SiteHistoryDetail detail, SiteHistoryQuery query,
            boolean subjectKnown, Function<SiteSeriesPoint, Optional<T>> read) {
        Objects.requireNonNull(query, "query cannot be null");
        List<SiteHistorySample<T>> samples = new ArrayList<>();
        OptionalLong next = OptionalLong.empty();
        if (subjectKnown && !reducedWindow.isEmpty()) {
            int index = lowerBound(reducedWindow, point -> point.tickIndex(), query.firstTickIndex());
            int examined = 0;
            while (index < reducedWindow.size()) {
                SiteSeriesPoint point = reducedWindow.get(index);
                if (point.tickIndex() > query.lastTickIndex()) break;
                if (examined == query.maxSamples()) {
                    next = OptionalLong.of(point.tickIndex());
                    break;
                }
                read.apply(point).ifPresent(value -> samples.add(new SiteHistorySample<>(
                        point.tickIndex(), point.site().elapsedSeconds(), value)));
                examined++;
                index++;
            }
        }
        return new SiteHistoryPage<>(detail, samples, query, next, subjectKnown,
                reducedWindow.isEmpty() ? 0L : reducedWindow.get(0).tickIndex(),
                reducedWindow.isEmpty() ? 0L : reducedWindow.get(reducedWindow.size() - 1).tickIndex());
    }

    private <T> SiteHistoryPage<T> fullPage(SiteHistoryDetail detail, SiteHistoryQuery query,
            RoomCode room, Function<DatacenterSimulationStepSnapshot, Optional<T>> read) {
        Objects.requireNonNull(query, "query cannot be null");
        boolean subjectKnown = identity.declares(room) && subjectExists(room, read);
        List<SiteHistorySample<T>> samples = new ArrayList<>();
        OptionalLong next = OptionalLong.empty();
        if (subjectKnown) {
            int index = lowerBound(fullWindow, snapshot -> snapshot.tick().index(),
                    query.firstTickIndex());
            int examined = 0;
            while (index < fullWindow.size()) {
                DatacenterSiteSnapshot snapshot = fullWindow.get(index);
                if (snapshot.tick().index() > query.lastTickIndex()) break;
                if (examined == query.maxSamples()) {
                    next = OptionalLong.of(snapshot.tick().index());
                    break;
                }
                snapshot.findRoom(room).flatMap(read).ifPresent(value ->
                        samples.add(new SiteHistorySample<>(snapshot.tick().index(),
                                snapshot.tick().elapsedSeconds(), value)));
                examined++;
                index++;
            }
        }
        return new SiteHistoryPage<>(detail, samples, query, next, subjectKnown,
                fullWindow.isEmpty() ? 0L : fullWindow.get(0).tick().index(),
                fullWindow.isEmpty() ? 0L : fullWindow.get(fullWindow.size() - 1).tick().index());
    }

    /**
     * Whether a column, rack or server exists at all, answered from the newest publication the
     * full window holds. With an empty window nothing can be said, and the page reports the window
     * as empty so a caller never reads that silence as "no such rack".
     */
    private <T> boolean subjectExists(RoomCode room,
            Function<DatacenterSimulationStepSnapshot, Optional<T>> read) {
        if (fullWindow.isEmpty()) return false;
        return fullWindow.get(fullWindow.size() - 1).findRoom(room).flatMap(read).isPresent();
    }

    private static Optional<ServerDetailSample> findServer(DatacenterSimulationStepSnapshot step,
            ServerLocation location) {
        ServerEnergySnapshot energy = null;
        for (ServerEnergySnapshot server : step.energySnapshot().servers())
            if (location.equals(server.location())) {
                energy = server;
                break;
            }
        if (energy == null) return Optional.empty();
        ServerTemperatureSnapshot temperature = null;
        for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
            if (location.equals(server.location())) {
                temperature = server;
                break;
            }
        if (temperature == null) return Optional.empty();
        ServerHealthSnapshot health = null;
        for (ServerHealthSnapshot server : step.healthSnapshot().servers())
            if (location.equals(server.location())) {
                health = server;
                break;
            }
        if (health == null) return Optional.empty();
        return Optional.of(new ServerDetailSample(energy, temperature, health));
    }

    /** The first position whose tick is at least {@code target}, or {@code size()} if there is none. */
    private static <T> int lowerBound(Ring<T> ring, ToLongFunction<T> tickOf, long target) {
        int low = 0;
        int high = ring.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (tickOf.applyAsLong(ring.get(middle)) < target) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private record Prepared(DatacenterSiteSnapshot snapshot, SiteSeriesPoint point) {
    }

    /**
     * A bounded ring over an array that grows towards its bound and then stops.
     *
     * <p>{@link #reserve()} is the only operation that allocates, and it is called before anything
     * becomes visible. {@link #add(Object)} then writes into a slot that already exists, which is
     * why committing a tick cannot fail. A full ring overwrites its oldest slot, which both evicts
     * the entry and drops the only reference this ring held to it.
     */
    private static final class Ring<T> {

        private static final int INITIAL_SLOTS = 16;

        private final int capacity;
        private Object[] slots;
        private int head;
        private int size;

        Ring(int capacity) {
            this.capacity = capacity;
            this.slots = new Object[0];
        }

        /** Grows the array if the next {@link #add(Object)} would otherwise need to. */
        void reserve() {
            if (capacity == 0 || size < slots.length || slots.length == capacity) return;
            int grown = slots.length == 0
                    ? Math.min(capacity, INITIAL_SLOTS)
                    : (int) Math.min(capacity, (long) slots.length * 2L);
            Object[] moved = new Object[grown];
            for (int index = 0; index < size; index++) moved[index] = slots[(head + index) % slots.length];
            slots = moved;
            head = 0;
        }

        /** Writes one entry, evicting the oldest when the ring is at its bound. Never allocates. */
        void add(T value) {
            if (capacity == 0) return;
            if (size == slots.length) {
                // The array is full. Under the contract of this class reserve() has already run,
                // so a full array means the bound was reached: the new entry takes the oldest slot,
                // which both evicts that entry and drops the only reference this ring held to it.
                slots[head] = value;
                head = (head + 1) % slots.length;
                return;
            }
            slots[(head + size) % slots.length] = value;
            size++;
        }

        int size() {
            return size;
        }

        boolean isEmpty() {
            return size == 0;
        }

        @SuppressWarnings("unchecked")
        T get(int index) {
            return (T) slots[(head + index) % slots.length];
        }

        void clear() {
            for (int index = 0; index < slots.length; index++) slots[index] = null;
            head = 0;
            size = 0;
        }
    }
}

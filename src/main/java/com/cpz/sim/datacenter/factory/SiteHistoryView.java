package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ColumnOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Everything a reader may do with a site's history, which is read it.
 *
 * <p>The store that holds a history belongs to the coordinator alone: it is the only object that
 * records into it, clears it and replaces it, and it never hands that store out. What it hands out
 * is this view, which has no way of recording, evicting or clearing anything. Ownership stays
 * where the ticks are confirmed.
 *
 * <p>Every method here is pure. Reading a history takes no sample, advances no room, consumes no
 * generator and touches no file, and it may be called any number of times, in any state, including
 * while the site has failed.
 *
 * @see SiteHistoryStore
 */
interface SiteHistoryView {

    /**
     * @return the names of the run this history belongs to
     */
    SiteSeriesIdentity identity();

    /**
     * @return how much of the run is kept
     */
    SiteHistoryPolicy policy();

    /**
     * @return the newest tick recorded, 0 when nothing has been
     */
    long lastRecordedTickIndex();

    /**
     * @return how many reduced points are held right now
     */
    int reducedSize();

    /**
     * @return how many whole publications are held right now
     */
    int fullSize();

    /**
     * @return the oldest tick the reduced window holds, empty when it holds nothing
     */
    OptionalLong oldestReducedTickIndex();

    /**
     * @return the oldest tick the full window holds, empty when it holds nothing
     */
    OptionalLong oldestFullTickIndex();

    /**
     * The reduced point of one tick.
     *
     * @param tickIndex the tick to read
     * @return it, empty when the reduced window no longer holds that tick
     */
    Optional<SiteSeriesPoint> findPoint(long tickIndex);

    /**
     * The whole publication of one tick.
     *
     * @param tickIndex the tick to read
     * @return it, empty when the full window no longer holds that tick
     */
    Optional<DatacenterSiteSnapshot> findSnapshot(long tickIndex);

    /**
     * What the whole site measured over an interval.
     *
     * @param query the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<SiteOperationalRow> siteSeries(SiteHistoryQuery query);

    /**
     * What one room measured over an interval.
     *
     * @param room  the room to read
     * @param query the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<RoomOperationalRow> roomSeries(RoomCode room, SiteHistoryQuery query);

    /**
     * What one aisle of one room measured over an interval.
     *
     * @param room      the room the aisle belongs to
     * @param aisleCode its code inside that room
     * @param query     the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<AisleOperationalRow> aisleSeries(RoomCode room, String aisleCode,
            SiteHistoryQuery query);

    /**
     * What one column of one room measured over an interval, from the retained publications.
     *
     * @param room   the room the column belongs to
     * @param column its code inside that room
     * @param query  the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<ColumnOperationalSnapshot> columnSeries(RoomCode room, String column,
            SiteHistoryQuery query);

    /**
     * What one rack of one room measured over an interval, from the retained publications.
     *
     * @param room     the room the rack belongs to
     * @param location its column and code inside that room
     * @param query    the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<RackOperationalSnapshot> rackSeries(RoomCode room, RackLocation location,
            SiteHistoryQuery query);

    /**
     * Everything the retained publications say about one server over an interval.
     *
     * @param room     the room the server stands in
     * @param location its column, rack and slot inside that room
     * @param query    the interval and the page size
     * @return one page of the answer
     */
    SiteHistoryPage<ServerDetailSample> serverSeries(RoomCode room, ServerLocation location,
            SiteHistoryQuery query);
}

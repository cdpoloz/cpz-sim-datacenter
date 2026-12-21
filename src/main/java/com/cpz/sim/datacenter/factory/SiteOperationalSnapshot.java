package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Map;
import java.util.Objects;

/**
 * What one completed step of a whole site amounts to: its electricity, its servers and its cooling
 * capacity, each aggregated across every room exactly once.
 *
 * <p>This is the operational half of a site snapshot. The structural half,
 * {@link DatacenterSiteSnapshot}, answers <em>when</em> the site stood and <em>what each room looked
 * like</em>; this answers <em>what the site as a whole was doing</em>, and nothing else. It does not
 * repeat the rooms, does not index them and does not let one be looked up: that is the other half's
 * job, and duplicating it here would be a second place for the two to disagree.
 *
 * <h2>One way in, and no second aggregate</h2>
 * <p>{@link #of(Map)} is the only way to build one. The constructor is private and takes the three
 * parts already computed, so there is no path by which a caller could hand in an aggregate of its
 * own — one built from different rooms, from a different tick, or from rooms a site snapshot never
 * validated. The three parts are therefore always of the same rooms by construction rather than by
 * assertion, which is the only way to be sure of it: three finished aggregates carry no record of
 * what they were computed from, so nothing downstream could ever check it.
 *
 * <p>Each of the three is computed once, from the one map it is given. If any of them refuses that
 * map, the refusal travels out of {@link #of(Map)} and no instance exists at all; a site is never
 * half aggregated.
 *
 * <h2>Three independent answers</h2>
 * <p>The parts share their rooms and nothing else. Electricity knows nothing of server counts;
 * cooling capacity is heat and never the electrical power of cooling; a site whose rooms report no
 * cooling power still has a thermal capacity, and one whose rooms captured no cooling still has a
 * PUE. Each part keeps its own absences, and none of them propagates into another.
 *
 * <h2>Immutable, and holding nothing alive</h2>
 * <p>The three parts are immutable values of primitives and {@code OptionalDouble}. Nothing of the
 * simulation is retained: not a definition, a model, a session, a provider, an engine or a history,
 * and not the map the aggregate was computed from. A site aggregate keeps describing the step it was
 * taken from however far the simulation runs afterwards, and survives the sessions being rebuilt.
 *
 * @author CPZ
 */
final class SiteOperationalSnapshot {

    private final SiteElectricalSnapshot electrical;
    private final SiteServerSnapshot servers;
    private final SiteCoolingSnapshot cooling;

    private SiteOperationalSnapshot(SiteElectricalSnapshot electrical, SiteServerSnapshot servers,
            SiteCoolingSnapshot cooling) {
        this.electrical = electrical;
        this.servers = servers;
        this.cooling = cooling;
    }

    /**
     * Aggregates one completed site step into its three operational answers.
     *
     * <p>All three are computed from this one map, in its order, each by its own aggregator and each
     * exactly once. The map is read and not kept.
     *
     * @param capturesByRoom one capture per room, in the declaration order of the site
     * @return the operational aggregate of that step
     *
     * @throws NullPointerException if the map is {@code null}, or holds a null key or value
     * @throws IllegalArgumentException if the map is empty, or if any of the three aggregates would
     *         not be coherent
     * @throws IllegalStateException if a room's own cooling capacity totals are inconsistent
     * @throws ArithmeticException if the server counters overflow a {@code long}
     */
    static SiteOperationalSnapshot of(Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom) {
        Objects.requireNonNull(capturesByRoom, "capturesByRoom cannot be null");
        return new SiteOperationalSnapshot(
                SiteElectricalAggregator.aggregate(capturesByRoom),
                SiteServerAggregator.aggregate(capturesByRoom),
                SiteCoolingAggregator.aggregate(capturesByRoom)
        );
    }

    /** Returns the site's installed and effective power, its accumulated energy and the two ratios. */
    SiteElectricalSnapshot electrical() {
        return electrical;
    }

    /** Returns the site's server population and the two averages its online servers support. */
    SiteServerSnapshot servers() {
        return servers;
    }

    /** Returns the site's thermal cooling capacity, used and available, and the fraction of it used. */
    SiteCoolingSnapshot cooling() {
        return cooling;
    }
}

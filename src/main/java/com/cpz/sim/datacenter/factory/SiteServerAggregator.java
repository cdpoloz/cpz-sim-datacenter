package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;

import java.util.Map;
import java.util.Objects;

/**
 * Adds the server population of the rooms of one completed step into a single site-wide result.
 *
 * <p>Pure and stateless: it reads the captures it is given, computes, and returns. It holds no
 * state between calls, retains nothing of what it read, and never touches a live model.
 *
 * <h2>Counting each server exactly once</h2>
 * <p>The counters come from the racks of each room and from nowhere else. A room publishes its
 * servers three times over — as racks, as columns and as server groups — and those are three views
 * of the same machines, not three populations. Racks are the one view that covers every installed
 * server exactly once, so columns and groups are never read here; adding them would count every
 * server in the site three times.
 *
 * <p>Nothing deduplicates by location, either. Two rooms are allowed to use the same column and
 * rack codes, so {@code C01/R01} in one room and {@code C01/R01} in another are different racks
 * holding different servers, and the site holds both.
 *
 * <p>Counting is {@code long} arithmetic, checked with {@link Math#addExact(long, long)}, so a
 * total that could not be represented is reported rather than wrapped into a smaller number.
 *
 * <h2>Weighting both averages by what they are averages of</h2>
 * <p>Each room is weighted by its own number of online servers, and each weighted sum is divided by
 * the site's total. Rooms of zero weight are left out <em>before</em> the multiplication, never
 * after it, and that order is the whole point: a room with nothing online reports its utilization
 * as {@link Double#NaN}, and {@code NaN × 0} is {@code NaN}, which would make the site's
 * utilization absent because of a room that has nothing to say about it.
 *
 * <p>Leaving such a room out also keeps its ambient air out of the result. The room reports that
 * air as its average server temperature, which is the local contract and is preserved exactly as it
 * is — but it describes a room, not a running server, and the site never mixes it into a mean of
 * server temperatures. No extreme is aggregated either.
 *
 * <p>Both weighted sums are accumulated in declaration order with a {@link CompensatedSum}, which
 * keeps the part each addition rounds away. Over a site of many rooms a mean built by plain addition
 * drifts away from the one the same figures have on paper, and drifts differently depending on which
 * room came first. An overflow of a weighted sum stays an infinity and is refused by
 * {@link SiteServerSnapshot}; it is never turned into the {@code NaN} that means "nothing is
 * online".
 *
 * <p>With nothing online anywhere, both site averages are {@code NaN}, including when the site has
 * a single room. That is the one place where the site deliberately does not copy the local
 * convention, and it is the only honest answer: there is nothing to average.
 *
 * @author CPZ
 */
final class SiteServerAggregator {

    private SiteServerAggregator() {
        throw new AssertionError("SiteServerAggregator is a stateless aggregator and is not instantiable");
    }

    /**
     * Aggregates the server population of every room of one completed step.
     *
     * @param capturesByRoom one capture per room, traversed in the order of the map
     * @return the site-wide server population of that step
     *
     * @throws NullPointerException if the map is {@code null}, or holds a null key or value
     * @throws IllegalArgumentException if the map is empty, if a room publishes an incoherent
     *         population or an average its own counters do not support, if weighting a room's
     *         average by its online servers overflows, or if the resulting site figures are not
     *         coherent
     * @throws ArithmeticException if the installed or online counters overflow a {@code long}
     */
    static SiteServerSnapshot aggregate(Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom) {
        Objects.requireNonNull(capturesByRoom, "capturesByRoom cannot be null");
        if (capturesByRoom.isEmpty()) throw new IllegalArgumentException("capturesByRoom cannot be empty");

        long installedServerCount = 0L;
        long onlineServerCount = 0L;
        CompensatedSum weightedTemperatureSum = new CompensatedSum();
        CompensatedSum weightedUtilizationSum = new CompensatedSum();

        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : capturesByRoom.entrySet()) {
            RoomCode code = Objects.requireNonNull(entry.getKey(),
                    "capturesByRoom cannot contain a null room code");
            DatacenterSimulationStepSnapshot step = Objects.requireNonNull(entry.getValue(),
                    "capturesByRoom['" + code.value() + "'] cannot be null");
            DatacenterOperationalSnapshot operational = step.operationalSnapshot();

            long roomInstalled = 0L;
            long roomOnline = 0L;
            for (RackOperationalSnapshot rack : operational.racks().values()) {
                roomInstalled = Math.addExact(roomInstalled, rack.installedServerCount());
                roomOnline = Math.addExact(roomOnline, rack.onlineServerCount());
            }
            if (roomOnline > roomInstalled)
                throw new IllegalArgumentException("room '" + code.value() + "' counts more online servers"
                        + " than installed ones: online=" + roomOnline + ", installed=" + roomInstalled);

            installedServerCount = Math.addExact(installedServerCount, roomInstalled);
            onlineServerCount = Math.addExact(onlineServerCount, roomOnline);

            // A room of zero weight is left out before it can multiply anything.
            if (roomOnline == 0L) continue;
            weightedTemperatureSum.add(weight(code, "averageOnlineServerTemperatureCelsius",
                    operational.averageOnlineServerTemperatureCelsius(), roomOnline));
            weightedUtilizationSum.add(weight(code, "totalItUtilization",
                    operational.totalItUtilization(), roomOnline));
        }

        double averageOnlineServerTemperatureCelsius = onlineServerCount == 0L
                ? Double.NaN
                : weightedTemperatureSum.total() / onlineServerCount;
        double totalItUtilization = onlineServerCount == 0L
                ? Double.NaN
                : weightedUtilizationSum.total() / onlineServerCount;

        return new SiteServerSnapshot(
                installedServerCount,
                onlineServerCount,
                installedServerCount - onlineServerCount,
                averageOnlineServerTemperatureCelsius,
                totalItUtilization
        );
    }

    /**
     * Returns one room's weighted contribution to an average, after checking the room's own figure.
     *
     * <p>This only ever runs for a room that has online servers, so the room is required to publish
     * a usable average: its own capture guarantees one, and depending on that silently would make a
     * later change there surface as a wrong site number instead of an error.
     *
     * @throws IllegalArgumentException if the room publishes no usable average although it counts
     *         online servers
     */
    private static double weight(RoomCode code, String name, double value, long onlineServerCount) {
        if (!Double.isFinite(value))
            throw new IllegalArgumentException("room '" + code.value() + "' counts " + onlineServerCount
                    + " online servers but publishes no usable " + name + ": " + value);
        double weighted = value * onlineServerCount;
        if (!Double.isFinite(weighted))
            throw new IllegalArgumentException("room '" + code.value() + "' overflows its " + name
                    + " when weighted by " + onlineServerCount + " online servers: " + value);
        return weighted;
    }
}

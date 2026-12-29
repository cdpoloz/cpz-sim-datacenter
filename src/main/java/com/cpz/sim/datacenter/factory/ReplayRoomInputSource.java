package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.input.ServerPowerInputSource;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationTick;

import java.time.Instant;
import java.util.Objects;

/**
 * The authoritative input of a replayed room: one recorded observation per server and per tick.
 *
 * <p>It answers the two interfaces a room's composition reads from, and which of the two is wired
 * in is decided by the effective mode, exactly as it is for a generated source. One instance serves
 * one room.
 *
 * <h2>From a tick to an instant</h2>
 * <p>The only thing taken from the tick is its <b>index</b>, which is the point of the run's grid:
 * index {@code 1} is the first point, index {@code k} the {@code k}-th. The instant asked of the
 * workbook is then {@code startUtc + (k-1)·step}, computed by the plan. The engine's elapsed time
 * is never read and never converted into a timestamp, so the clock of Foundation is left exactly as
 * it is and two rooms whose series start at different instants are still asked the same question.
 *
 * <h2>What it does not do</h2>
 * <p>A recorded fraction is handed over as recorded. No workload factor, no noise, no role
 * multiplier and no scaling of any kind is applied to it: those belong to the generated sources,
 * and {@link RoomInputSourceFactory} is the only place that builds them. The non-authoritative
 * metric of the same row is left untouched as well; the simulation derives its own, and the
 * observation stays available beside it.
 *
 * <p>Reading is <b>stateless</b>. The selection is a lookup in an immutable, ordered series, so
 * reading the same tick twice gives the same row, reading one room never affects another, and
 * nothing here can be exhausted, advanced or reset. {@link #reset()} is therefore a declared no-op:
 * there is no position to return to.
 *
 * @author CPZ
 */
final class ReplayRoomInputSource implements WorkloadSource, ServerPowerInputSource {

    private final RoomDatasetImport imported;
    private final SiteDatasetPlan plan;

    /**
     * @param imported the verified observations of one room
     * @param plan the run whose grid decides which instant each tick asks for
     *
     * @throws NullPointerException if either argument is {@code null}
     */
    ReplayRoomInputSource(RoomDatasetImport imported, SiteDatasetPlan plan) {
        this.imported = Objects.requireNonNull(imported, "imported cannot be null");
        this.plan = Objects.requireNonNull(plan, "plan cannot be null");
    }

    /**
     * The recorded fraction of one server at one tick.
     *
     * @param server the server being read
     * @param tick the tick, whose index is the point of the grid
     * @return the recorded {@code utilizationFraction}, unscaled
     *
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalStateException if the tick is outside the run's grid
     * @throws SiteDatasetAvailabilityException if there is no usable observation
     */
    @Override
    public double getUtilization(Server server, SimulationTick tick) {
        return value(server, tick, "utilizationFraction");
    }

    /**
     * The recorded electrical power of one server at one tick.
     *
     * @param server the server being read
     * @param tick the tick, whose index is the point of the grid
     * @return the recorded {@code electricalPowerWatts}, unscaled
     *
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalStateException if the tick is outside the run's grid
     * @throws SiteDatasetAvailabilityException if there is no usable observation
     */
    @Override
    public double currentPowerWatts(Server server, SimulationTick tick) {
        return value(server, tick, "electricalPowerWatts");
    }

    /**
     * Returns this source to its initial state, which costs nothing because it has none.
     *
     * <p>Declared rather than inherited: both interfaces this class answers offer a default
     * {@code reset()}, and a class that implements the two has to say which behaviour is its own.
     * A recorded series has no position, no generator and no accumulated state, so a reset is a
     * no-op and the next read of a given tick returns exactly what the previous one did.
     */
    @Override
    public void reset() {
        // A recorded series has nothing to rewind.
    }

    /**
     * The room this source reads for.
     *
     * @return the imported observations behind it
     */
    RoomDatasetImport imported() {
        return imported;
    }

    private double value(Server server, SimulationTick tick, String metric) {
        Objects.requireNonNull(server, "server cannot be null");
        Objects.requireNonNull(tick, "tick cannot be null");
        int point = pointOf(tick);
        Instant requested = plan.queryAt(point);
        DatasetRow row = SiteDatasetCoverage.select(imported, server.getLocation(), point, requested,
                SiteDatasetAvailabilityPhase.TICK);
        Double value = row.number(metric);
        if (value == null)
            // Unreachable after an import, which refuses a series missing its authoritative metric.
            throw new IllegalStateException("the observation of '" + server.getCode() + "' at "
                    + requested + " carries no " + metric);
        return value;
    }

    /** The grid is one-based and finite; a tick outside it is a run that was let past its end. */
    private int pointOf(SimulationTick tick) {
        long index = tick.index();
        if (index < 1 || index > plan.points())
            throw new IllegalStateException("room '" + imported.room().value() + "' was asked for"
                    + " tick " + index + ", which is outside the " + plan.points()
                    + " points this run replays");
        return (int) index;
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Adds the thermal cooling capacity of the rooms of one completed step into a single site-wide
 * result.
 *
 * <p>Pure and stateless: it reads the captures it is given, computes, and returns. It holds no
 * state between calls, retains nothing of what it read, and never touches a live model.
 *
 * <h2>One algorithm, used from both ends</h2>
 * <p>Each room's two totals come from
 * {@link DatacenterOperationalSnapshot#coolingCapacityTotals()}, the same method the room's own
 * {@link DatacenterOperationalSnapshot#globalCoolingCapacityUtilization()} is computed from. The
 * algorithm is not reimplemented here, so the room's figures and the site's can never drift apart:
 * the summation of zone capacity, the contribution of dedicated rack equipment, the allocation
 * check against enabled capacity and its weight tolerance all live in one place and are exercised
 * from both.
 *
 * <p>That also means every room is validated before anything is added. A room whose allocation
 * exceeds its enabled capacity, or whose totals are not finite, is refused where it is read — never
 * averaged away against a healthy room.
 *
 * <h2>Sums, then the quotient</h2>
 * <p>The site's fraction is the quotient of the summed totals and never a mean of the rooms' own
 * fractions, which would weight a small room like a large one. The watts are summed as watts: no
 * figure here is rebuilt from a ratio, and electrical power is never read, because a capacity to
 * remove heat is not a power drawn from the grid.
 *
 * <p>Both totals are accumulated in declaration order with a {@link CompensatedSum}, so the result
 * is deterministic and as close to the exact total as a {@code double} allows. An overflow stays an
 * infinity and is refused; it never becomes the absence that means "a room captured no cooling".
 *
 * <h2>Absence</h2>
 * <p>A room with neither cooling capture says nothing about the site's capacity, so one such room
 * leaves all three site figures without a value. The totals of the rooms that did capture are still
 * summed and checked on their own first — finite, not negative, and no more used than available — so
 * a broken subtotal is reported rather than hidden behind someone else's missing capture. The checks
 * are the same whether the site figures end up published or absent.
 *
 * @author CPZ
 */
final class SiteCoolingAggregator {

    private SiteCoolingAggregator() {
        throw new AssertionError("SiteCoolingAggregator is a stateless aggregator and is not instantiable");
    }

    /**
     * Aggregates the thermal cooling capacity of every room of one completed step.
     *
     * @param capturesByRoom one capture per room, traversed in the order of the map
     * @return the site-wide thermal capacity of that step
     *
     * @throws NullPointerException if the map is {@code null}, or holds a null key or value
     * @throws IllegalArgumentException if the map is empty, if the capacities of the rooms that did
     *         capture do not add up to a sound subtotal — which includes a sum that overflowed to
     *         infinity — or if the resulting site figures are not coherent
     * @throws IllegalStateException if a room's own capacity totals are non-finite or inconsistent
     */
    static SiteCoolingSnapshot aggregate(Map<RoomCode, DatacenterSimulationStepSnapshot> capturesByRoom) {
        Objects.requireNonNull(capturesByRoom, "capturesByRoom cannot be null");
        if (capturesByRoom.isEmpty()) throw new IllegalArgumentException("capturesByRoom cannot be empty");

        CompensatedSum usedWatts = new CompensatedSum();
        CompensatedSum availableWatts = new CompensatedSum();
        boolean capacityAbsent = false;

        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : capturesByRoom.entrySet()) {
            RoomCode code = Objects.requireNonNull(entry.getKey(),
                    "capturesByRoom cannot contain a null room code");
            DatacenterSimulationStepSnapshot step = Objects.requireNonNull(entry.getValue(),
                    "capturesByRoom['" + code.value() + "'] cannot be null");

            Optional<DatacenterOperationalSnapshot.CoolingCapacityTotals> totals =
                    step.operationalSnapshot().coolingCapacityTotals();
            if (totals.isEmpty()) {
                capacityAbsent = true;
                continue;
            }
            usedWatts.add(totals.orElseThrow().usedWatts());
            availableWatts.add(totals.orElseThrow().availableWatts());
        }

        double knownUsedWatts = usedWatts.total();
        double knownAvailableWatts = availableWatts.total();
        requireSoundSubtotal(knownUsedWatts, "usedCoolingCapacityWatts");
        requireSoundSubtotal(knownAvailableWatts, "availableCoolingCapacityWatts");
        if (knownUsedWatts > knownAvailableWatts)
            throw new IllegalArgumentException("the rooms that did capture cooling used more capacity"
                    + " than they had available: used=" + knownUsedWatts + " W, available="
                    + knownAvailableWatts + " W");
        if (capacityAbsent)
            return new SiteCoolingSnapshot(OptionalDouble.empty(), OptionalDouble.empty(),
                    OptionalDouble.empty());

        return new SiteCoolingSnapshot(
                OptionalDouble.of(knownUsedWatts),
                OptionalDouble.of(knownAvailableWatts),
                OptionalDouble.of(knownAvailableWatts == 0.0 ? 0.0 : knownUsedWatts / knownAvailableWatts)
        );
    }

    /**
     * Requires the subtotal of the rooms that did capture cooling to be sound on its own.
     *
     * <p>This runs whether or not the site figure is about to be published, because a subtotal that
     * overflowed is a broken site and not a missing one.
     *
     * @throws IllegalArgumentException if the capacities that exist overflowed when added
     */
    private static void requireSoundSubtotal(double subtotal, String name) {
        if (!Double.isFinite(subtotal) || subtotal < 0.0)
            throw new IllegalArgumentException("the " + name + " the rooms did capture do not add up to a"
                    + " usable subtotal; an infinity means they overflowed: " + subtotal + " W");
    }
}

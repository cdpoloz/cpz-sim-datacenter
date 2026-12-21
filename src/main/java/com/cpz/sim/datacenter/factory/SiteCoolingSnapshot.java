package com.cpz.sim.datacenter.factory;

import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Site-wide thermal cooling capacity of one completed step: how much heat the site removed, how
 * much it could have removed, and what fraction of that it used.
 *
 * <p>This is a value, not a calculation. {@link SiteCoolingAggregator} is the only thing that builds
 * one from the rooms of a step, and this record is the single gate the three figures pass through.
 *
 * <h2>Heat, and only heat</h2>
 * <p>Both totals are thermal watts. Electrical power is a different quantity with a different unit
 * of meaning, lives in {@link SiteElectricalSnapshot}, and never appears here. Nothing is derived
 * from the other either: the watts are summed as watts, never rebuilt from a ratio.
 *
 * <h2>The fraction is a quotient of sums, not a mean of quotients</h2>
 * <p>{@link #coolingCapacityUtilization()} is the site's used total divided by its available total.
 * Averaging the rooms' own fractions would weight a small room the same as a large one and give a
 * different, wrong answer.
 *
 * <h2>All three, or none</h2>
 * <p>A room that captured no cooling at all says nothing about the site's capacity — not that it is
 * zero, and not that it is anything else. One such room therefore leaves all three figures without
 * a value, because a total that silently omitted a room would understate the site and a fraction
 * built on it would be wrong in a way no caller could detect.
 *
 * <p>Absence is {@link OptionalDouble#empty()} on all three together. A site whose rooms did capture
 * cooling always publishes all three, even when every one of them is zero: zero capacity used out of
 * zero available is a fact about the site, and its fraction is {@code 0.0}, not a gap.
 *
 * <p>There is no site-wide deficit and no site-wide remaining capacity. Those are properties of a
 * zone, where the air actually is; adding them across rooms would invent a figure no room reported.
 *
 * @param usedCoolingCapacityWatts thermal capacity the site used, or empty when a room captured none
 * @param availableCoolingCapacityWatts thermal capacity the site had available, or empty likewise
 * @param coolingCapacityUtilization used divided by available, or empty likewise; a site with zero
 *        available capacity reports {@code 0.0}
 *
 * @author CPZ
 */
record SiteCoolingSnapshot(
        OptionalDouble usedCoolingCapacityWatts,
        OptionalDouble availableCoolingCapacityWatts,
        OptionalDouble coolingCapacityUtilization
) {

    /**
     * Validates one site-wide thermal capacity result.
     *
     * <p>Checks run in this order, so the first failure is the most specific one that applies:</p>
     * <ol>
     *   <li>none of the three is {@code null};</li>
     *   <li>the three agree about whether the site has an answer at all: present together or absent
     *       together, because they all come from the same rooms;</li>
     *   <li>when present, both totals are finite and not negative — an infinity is an overflowed sum
     *       and not a capacity — and no more capacity was used than was available;</li>
     *   <li>the fraction is exactly the quotient of those totals, or exactly {@code 0.0} when there
     *       was no available capacity to divide by.</li>
     * </ol>
     *
     * @throws NullPointerException if any of the three is {@code null}
     * @throws IllegalArgumentException if presence does not agree across the three, if a total is
     *         infinite or negative, if more was used than was available, or if the fraction is not
     *         the quotient of the totals it claims to come from
     */
    SiteCoolingSnapshot {
        Objects.requireNonNull(usedCoolingCapacityWatts, "usedCoolingCapacityWatts cannot be null");
        Objects.requireNonNull(availableCoolingCapacityWatts, "availableCoolingCapacityWatts cannot be null");
        Objects.requireNonNull(coolingCapacityUtilization, "coolingCapacityUtilization cannot be null");
        boolean present = usedCoolingCapacityWatts.isPresent();
        if (availableCoolingCapacityWatts.isPresent() != present
                || coolingCapacityUtilization.isPresent() != present)
            throw new IllegalArgumentException("the three site cooling figures come from the same rooms and"
                    + " must be present together or absent together: used=" + usedCoolingCapacityWatts
                    + ", available=" + availableCoolingCapacityWatts
                    + ", utilization=" + coolingCapacityUtilization);
        if (present) {
            double usedWatts = usedCoolingCapacityWatts.orElseThrow();
            double availableWatts = availableCoolingCapacityWatts.orElseThrow();
            requireCapacity(usedWatts, "usedCoolingCapacityWatts");
            requireCapacity(availableWatts, "availableCoolingCapacityWatts");
            if (usedWatts > availableWatts)
                throw new IllegalArgumentException("usedCoolingCapacityWatts must not exceed"
                        + " availableCoolingCapacityWatts: used=" + usedWatts + " W, available="
                        + availableWatts + " W");
            double expected = availableWatts == 0.0 ? 0.0 : usedWatts / availableWatts;
            if (Double.compare(coolingCapacityUtilization.orElseThrow(), expected) != 0)
                throw new IllegalArgumentException("coolingCapacityUtilization must equal"
                        + " usedCoolingCapacityWatts divided by availableCoolingCapacityWatts: expected "
                        + expected + ", found " + coolingCapacityUtilization.orElseThrow());
        }
    }

    /**
     * Requires one thermal total to be a capacity rather than an overflow or a negative figure.
     *
     * @throws IllegalArgumentException if the total is not finite or is negative
     */
    private static void requireCapacity(double watts, String name) {
        if (!Double.isFinite(watts) || watts < 0.0)
            throw new IllegalArgumentException(name + " must be finite and >= 0; an infinity means the"
                    + " sum overflowed: " + watts + " W");
    }

    /** Returns whether every room of the site captured cooling, and the three figures therefore exist. */
    boolean hasCapacity() {
        return usedCoolingCapacityWatts.isPresent();
    }
}

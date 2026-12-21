package com.cpz.sim.datacenter.factory;

/**
 * A running total that keeps the bits plain addition throws away, in the order it is given them.
 *
 * <p>Adding {@code double}s one after another loses, at every step, whatever did not fit in the
 * result. Over a site of many rooms those losses accumulate and the total drifts away from the sum
 * the same figures have on paper — and it drifts by a different amount depending on which room came
 * first. This keeps the lost part in a second variable and folds it back in at the end, so the
 * total is as close to the exact one as a {@code double} can be, and two sites holding the same
 * rooms in a different order agree far more often than they otherwise would.
 *
 * <p>The algorithm is Kahan–Babuška–Neumaier: for each contribution the term that was rounded away
 * is recovered exactly and carried, whether the running total or the new contribution is the larger
 * of the two. It is deterministic — the same contributions in the same order always give the same
 * bits — and it is sequential by construction, with no parallelism and no reassociation.
 *
 * <h2>An overflow stays an overflow</h2>
 * <p>This matters more than the precision. Once a running total leaves the finite range, the carried
 * term becomes the difference of two infinities, which is {@code NaN}, and that {@code NaN} would
 * spread into the total on the very next step. A site that reads {@code NaN} as "a room did not
 * report this" would then publish an overflowed total as a <em>missing</em> one — a broken site
 * reported as a merely incomplete one.
 *
 * <p>So an overflow is latched: the compensation is dropped the moment the plain total stops being
 * finite, and the infinity is kept and returned as it is. {@link #total()} never turns an overflow
 * into {@code NaN}, and callers go on telling the two apart by testing for finiteness.
 *
 * <p>Absence is not this class's business and is never added into it. A contribution that is not
 * finite is a caller's mistake and is refused outright, so the only way a total here can stop being
 * finite is a genuine overflow of real figures.
 *
 * @author CPZ
 */
final class CompensatedSum {

    private double sum = 0.0;

    /** What rounding threw away so far, recovered exactly and folded back in by {@link #total()}. */
    private double compensation = 0.0;

    /** Latched once the plain total leaves the finite range, after which nothing is compensated. */
    private boolean overflowed = false;

    /**
     * Adds one contribution to the total, in the order it arrives.
     *
     * @param value the contribution, which must be finite
     *
     * @throws IllegalArgumentException if the contribution is not finite, because an absence belongs
     *         to the caller to track and an infinity is not a figure to add
     */
    void add(double value) {
        if (!Double.isFinite(value))
            throw new IllegalArgumentException("a compensated sum only takes finite contributions;"
                    + " an absence is the caller's to track and is never added: " + value);
        if (overflowed) return;
        double updated = sum + value;
        if (!Double.isFinite(updated)) {
            // Compensating past this point would subtract one infinity from another and poison the
            // total with NaN, which a caller would read as an absence. Keep the overflow visible.
            sum = updated;
            compensation = 0.0;
            overflowed = true;
            return;
        }
        if (Math.abs(sum) >= Math.abs(value)) compensation += (sum - updated) + value;
        else compensation += (value - updated) + sum;
        sum = updated;
    }

    /**
     * Returns the total of everything added so far.
     *
     * @return the compensated total, or the infinity the contributions overflowed to — never
     *         {@link Double#NaN}
     */
    double total() {
        return overflowed ? sum : sum + compensation;
    }
}

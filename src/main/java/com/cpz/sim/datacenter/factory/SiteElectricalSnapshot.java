package com.cpz.sim.datacenter.factory;

/**
 * Site-wide electrical result of one completed step: installed and effective IT power, the
 * electrical power of cooling, their facility totals, and the two ratios those totals support.
 *
 * <p>This is a value, not a calculation. {@link SiteElectricalAggregator} is the only thing that
 * builds one from the rooms of a step, and this record is the single gate every field passes
 * through, so a figure that could not have come from a real site is rejected here rather than
 * published.
 *
 * <h2>Watts and watt-hours never meet</h2>
 * <p>The six power fields describe one instant and the four energy fields describe everything
 * accumulated up to it. Nothing here converts between them: watts are never integrated to fill in a
 * missing accumulator, and an accumulated figure is never rebuilt from the power of a single tick.
 * That is why the two groups are validated independently and may legitimately disagree about what
 * is known — a site whose rooms report cooling power but keep no electrical ledger has a usable
 * {@link #pue()} and no {@link #energyPue()} at all.
 *
 * <h2>Absence is {@code NaN}, and it only spreads to what depends on it</h2>
 * <p>IT is mandatory: {@link #idleItPowerWatts()}, {@link #maxItPowerWatts()},
 * {@link #currentItPowerWatts()} and {@link #consumedItEnergyWh()} are always finite and never
 * negative, because every room publishes them on every route. Everything else may be absent, and
 * absence is written as {@link Double#NaN}:
 *
 * <ul>
 *   <li>a room without electrical cooling power leaves {@link #coolingPowerWatts()},
 *       {@link #totalFacilityPowerWatts()} and {@link #pue()} absent, and says nothing about IT
 *       power or about any accumulated figure;</li>
 *   <li>a room without the facility ledger leaves {@link #consumedCoolingEnergyWh()},
 *       {@link #consumedFacilityEnergyWh()} and {@link #energyPue()} absent, and says nothing about
 *       accumulated IT energy or about any power figure.</li>
 * </ul>
 *
 * <p>A ratio whose denominator is zero is absent for that reason alone and invalidates nothing
 * else: a site drawing no IT power still has a known facility total, which is exactly the cooling
 * it is drawing. The same holds in reverse — a room that cannot state a ratio of its own does not
 * stop the site from stating one, because the site ratio is computed from the site totals and never
 * averaged over rooms.
 *
 * <p>{@link Double#NaN} marks absence and nothing else. An infinity is not an absence but an
 * overflowed sum, and is rejected; so is a negative figure and so is a ratio that does not match
 * the totals it claims to come from. Nothing is ever saturated or replaced with zero to keep a
 * field presentable.
 *
 * @param idleItPowerWatts idle power of every installed server of the site
 * @param maxItPowerWatts maximum power of every installed server of the site
 * @param currentItPowerWatts effective IT power drawn at this step
 * @param coolingPowerWatts electrical power of cooling, room and rack equipment together, or
 *        {@code NaN} when any room of the site does not report it
 * @param totalFacilityPowerWatts {@code currentItPowerWatts + coolingPowerWatts}, or {@code NaN}
 *        when cooling power is absent
 * @param pue {@code totalFacilityPowerWatts / currentItPowerWatts}, or {@code NaN} when cooling
 *        power is absent or no IT power is drawn
 * @param consumedItEnergyWh IT energy accumulated by the site up to this step
 * @param consumedCoolingEnergyWh cooling energy accumulated by the site, room and rack equipment
 *        together, or {@code NaN} when any room keeps no facility ledger
 * @param consumedFacilityEnergyWh {@code consumedItEnergyWh + consumedCoolingEnergyWh}, or
 *        {@code NaN} when accumulated cooling energy is absent
 * @param energyPue {@code consumedFacilityEnergyWh / consumedItEnergyWh}, or {@code NaN} when
 *        accumulated cooling energy is absent or no IT energy has been consumed
 *
 * @author CPZ
 */
record SiteElectricalSnapshot(
        double idleItPowerWatts,
        double maxItPowerWatts,
        double currentItPowerWatts,
        double coolingPowerWatts,
        double totalFacilityPowerWatts,
        double pue,
        double consumedItEnergyWh,
        double consumedCoolingEnergyWh,
        double consumedFacilityEnergyWh,
        double energyPue
) {

    /**
     * Validates one site-wide electrical result, field by field and then as a whole.
     *
     * <p>Checks run in this order, so the first failure is the most specific one that applies:</p>
     * <ol>
     *   <li>the four mandatory IT figures are finite and not negative. {@code NaN} is refused
     *       because IT is reported on every route, and an infinity is refused because it is an
     *       overflowed sum rather than a measurement;</li>
     *   <li>installed capacity is coherent: idle power does not exceed maximum power, and neither
     *       does the effective power. Both hold room by room, so both hold for their sums, and a
     *       violation means the figures did not come from the same rooms;</li>
     *   <li>the optional figures are either absent or finite and not negative, each on its own, so
     *       a known subtotal is still checked when another contribution is missing;</li>
     *   <li>the power group agrees with itself: cooling power and the facility total are known
     *       together or absent together, the total is exactly their sum, and the ratio is exactly
     *       the total divided by effective IT power — or absent, when there is no cooling power to
     *       add or no IT power to divide by;</li>
     *   <li>the energy group agrees with itself in the same way, and entirely independently.</li>
     * </ol>
     *
     * <p>The derived fields are compared with {@link Double#compare} and no tolerance. The
     * aggregator computes them from these very operands with these very operations, so equality is
     * exact; a tolerance here would hide a wrong formula instead of catching it.
     *
     * @throws IllegalArgumentException if a mandatory figure is absent, if any figure is infinite
     *         or negative, if installed capacity is incoherent, or if a total or a ratio does not
     *         match the figures it claims to come from
     */
    SiteElectricalSnapshot {
        requireReported(idleItPowerWatts, "idleItPowerWatts");
        requireReported(maxItPowerWatts, "maxItPowerWatts");
        requireReported(currentItPowerWatts, "currentItPowerWatts");
        requireReported(consumedItEnergyWh, "consumedItEnergyWh");
        if (idleItPowerWatts > maxItPowerWatts)
            throw new IllegalArgumentException("idleItPowerWatts must not exceed maxItPowerWatts: idle="
                    + idleItPowerWatts + " W, max=" + maxItPowerWatts + " W");
        if (currentItPowerWatts > maxItPowerWatts)
            throw new IllegalArgumentException("currentItPowerWatts must not exceed maxItPowerWatts: current="
                    + currentItPowerWatts + " W, max=" + maxItPowerWatts + " W");
        requireReportedOrAbsent(coolingPowerWatts, "coolingPowerWatts");
        requireReportedOrAbsent(totalFacilityPowerWatts, "totalFacilityPowerWatts");
        requireReportedOrAbsent(consumedCoolingEnergyWh, "consumedCoolingEnergyWh");
        requireReportedOrAbsent(consumedFacilityEnergyWh, "consumedFacilityEnergyWh");
        requireCoherentRatio("pue", currentItPowerWatts, coolingPowerWatts, totalFacilityPowerWatts,
                pue, "coolingPowerWatts", "totalFacilityPowerWatts", "currentItPowerWatts");
        requireCoherentRatio("energyPue", consumedItEnergyWh, consumedCoolingEnergyWh,
                consumedFacilityEnergyWh, energyPue, "consumedCoolingEnergyWh",
                "consumedFacilityEnergyWh", "consumedItEnergyWh");
    }

    /**
     * Requires a figure every room reports on every route.
     *
     * @throws IllegalArgumentException if the figure is absent, infinite or negative
     */
    private static void requireReported(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0)
            throw new IllegalArgumentException(name + " must be finite and >= 0 because IT is reported"
                    + " on every route; an infinity means the sum overflowed: " + value);
    }

    /**
     * Requires a figure that may legitimately be absent, and checks it whenever it is present.
     *
     * @throws IllegalArgumentException if the figure is infinite or negative
     */
    private static void requireReportedOrAbsent(double value, String name) {
        if (Double.isNaN(value)) return;
        if (!Double.isFinite(value) || value < 0.0)
            throw new IllegalArgumentException(name + " must be finite and >= 0 when it is present;"
                    + " absence is NaN and an infinity means the sum overflowed: " + value);
    }

    /**
     * Requires one of the two {@code total = base + contribution}, {@code ratio = total / base}
     * groups to agree with itself.
     *
     * <p>Both groups have the same shape, and both are checked the same way: the contribution and
     * the total are known together or absent together; a known total is exactly the sum; and the
     * ratio is exactly the quotient, or absent when there is nothing to divide by. The base is
     * already known to be finite and not negative when this runs.
     *
     * @param ratioName name of the ratio, for the message
     * @param base mandatory denominator and first addend
     * @param contribution optional second addend
     * @param total optional sum of the two
     * @param ratio optional quotient of the total by the base
     * @param contributionName name of the contribution, for the message
     * @param totalName name of the total, for the message
     * @param baseName name of the base, for the message
     *
     * @throws IllegalArgumentException if presence does not agree across the group, if the total is
     *         not the sum, if the ratio is not the quotient, or if the ratio is not a finite value
     *         of at least {@code 1.0}
     */
    private static void requireCoherentRatio(String ratioName, double base, double contribution,
            double total, double ratio, String contributionName, String totalName, String baseName) {
        if (Double.isNaN(contribution) != Double.isNaN(total))
            throw new IllegalArgumentException(contributionName + " and " + totalName + " must be known"
                    + " together or absent together: " + contributionName + "=" + contribution
                    + ", " + totalName + "=" + total);
        if (Double.isNaN(contribution)) {
            if (!Double.isNaN(ratio))
                throw new IllegalArgumentException(ratioName + " must be absent when " + contributionName
                        + " is absent: " + ratioName + "=" + ratio);
            return;
        }
        double expectedTotal = base + contribution;
        if (Double.compare(total, expectedTotal) != 0)
            throw new IllegalArgumentException(totalName + " must equal " + baseName + " plus "
                    + contributionName + ": expected " + expectedTotal + ", found " + total);
        if (base == 0.0) {
            if (!Double.isNaN(ratio))
                throw new IllegalArgumentException(ratioName + " must be absent when " + baseName
                        + " is zero: " + ratioName + "=" + ratio);
            return;
        }
        double expectedRatio = total / base;
        if (Double.compare(ratio, expectedRatio) != 0)
            throw new IllegalArgumentException(ratioName + " must equal " + totalName + " divided by "
                    + baseName + ": expected " + expectedRatio + ", found " + ratio);
        if (!Double.isFinite(ratio) || ratio < 1.0)
            throw new IllegalArgumentException(ratioName + " must be finite and >= 1.0: " + ratio);
    }

    /** Returns whether the electrical power of cooling, and with it the facility total, is known. */
    boolean hasCoolingPower() {
        return !Double.isNaN(coolingPowerWatts);
    }

    /** Returns whether accumulated cooling energy, and with it the facility total, is known. */
    boolean hasAccumulatedCoolingEnergy() {
        return !Double.isNaN(consumedCoolingEnergyWh);
    }
}

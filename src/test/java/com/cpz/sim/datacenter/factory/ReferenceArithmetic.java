package com.cpz.sim.datacenter.factory;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Totals worked out at a precision the code under test does not have.
 *
 * <p>A compensated sum is checked against something <b>better</b> than itself, never against a
 * second compensated sum and never against the accumulator that produced it. Every double has an
 * exact decimal value, and {@code new BigDecimal(double)} is that value, so adding a list of
 * doubles as {@link BigDecimal} and rounding once at the end gives the correctly rounded result of
 * the whole addition — the number a perfect accumulator would have reached.
 *
 * <p>That makes the comparison meaningful in both directions. A naive {@code double} loop drifts
 * from this reference on a list that mixes magnitudes; a compensated sum does not. So a test that
 * compares against this reference fails when compensation is removed, which a test comparing two
 * compensated sums with each other never would.
 *
 * <p>Nothing here calls {@link CompensatedSum}, an aggregator, a projection or a snapshot.
 *
 * @author CPZ
 */
final class ReferenceArithmetic {

    /** Enough digits that the rounding of the final step is the only one that happens. */
    private static final MathContext EXACT = new MathContext(80, RoundingMode.HALF_EVEN);

    private ReferenceArithmetic() {
        throw new AssertionError("ReferenceArithmetic is a static helper and is not instantiable");
    }

    /**
     * The correctly rounded sum of a list of doubles.
     *
     * <p>{@code NaN} and the infinities have no decimal value, so they are not summed: a list that
     * contains one is reported as that value, which is what an absence must stay. A list holding
     * both infinities is {@code NaN}, as {@code double} addition would make it.
     *
     * @param values the terms, in any order
     * @return the sum as the nearest {@code double}
     *
     * @throws NullPointerException if {@code values} is {@code null}
     */
    static double sum(List<Double> values) {
        Objects.requireNonNull(values, "values cannot be null");
        boolean positive = false;
        boolean negative = false;
        for (Double value : values) {
            if (value.isNaN()) return Double.NaN;
            if (value.isInfinite()) {
                if (value > 0) positive = true;
                else negative = true;
            }
        }
        if (positive && negative) return Double.NaN;
        if (positive) return Double.POSITIVE_INFINITY;
        if (negative) return Double.NEGATIVE_INFINITY;
        BigDecimal total = BigDecimal.ZERO;
        for (Double value : values) total = total.add(new BigDecimal(value), EXACT);
        return total.doubleValue();
    }

    /**
     * The correctly rounded mean of a list of doubles, or {@code NaN} for an empty list.
     *
     * @param values the terms
     * @return the mean as the nearest {@code double}
     */
    static double mean(List<Double> values) {
        Objects.requireNonNull(values, "values cannot be null");
        if (values.isEmpty()) return Double.NaN;
        double total = sum(values);
        if (Double.isNaN(total) || Double.isInfinite(total)) return total;
        return new BigDecimal(total).divide(BigDecimal.valueOf(values.size()), EXACT).doubleValue();
    }

    /**
     * The correctly rounded quotient of two sums, which is how a capacity ratio is defined.
     *
     * <p>A ratio of sums, never a mean of ratios: the two differ as soon as the denominators do,
     * and only the first one answers "how much of the whole plant is in use".
     *
     * @param numerators the terms of the numerator
     * @param denominators the terms of the denominator
     * @return the quotient, or {@code NaN} when the denominator is zero
     */
    static double ratioOfSums(List<Double> numerators, List<Double> denominators) {
        double denominator = sum(denominators);
        if (denominator == 0.0 || Double.isNaN(denominator)) return Double.NaN;
        double numerator = sum(numerators);
        if (Double.isNaN(numerator)) return Double.NaN;
        if (Double.isInfinite(numerator) || Double.isInfinite(denominator))
            return numerator / denominator;
        return new BigDecimal(numerator).divide(new BigDecimal(denominator), EXACT).doubleValue();
    }

    /**
     * The energy a constant power delivers over a step, in watt-hours.
     *
     * <p>Watts are a rate and watt-hours are an amount: the conversion is the whole point of the
     * distinction, so it is done here at full precision and never assumed to be a tick count.
     *
     * @param watts the power held over the step
     * @param step how long it was held
     * @return the energy in Wh as the nearest {@code double}
     *
     * @throws NullPointerException if {@code step} is {@code null}
     */
    static double wattHours(double watts, Duration step) {
        Objects.requireNonNull(step, "step cannot be null");
        if (Double.isNaN(watts) || Double.isInfinite(watts)) return watts;
        BigDecimal seconds = new BigDecimal(step.getSeconds())
                .add(new BigDecimal(step.getNano()).divide(BigDecimal.valueOf(1_000_000_000L), EXACT));
        return new BigDecimal(watts).multiply(seconds, EXACT)
                .divide(BigDecimal.valueOf(3600L), EXACT).doubleValue();
    }

    /**
     * The weighted mean of values whose weights are one or zero, which is what "online" means.
     *
     * <p>With nobody online there is no population to average, and the answer is {@code NaN} rather
     * than zero: a site with every server off has an <b>unknown</b> mean temperature, not a mean of
     * zero degrees.
     *
     * @param values one value per subject
     * @param online whether each subject counts
     * @return the mean over the counting subjects, or {@code NaN} when none counts
     *
     * @throws IllegalArgumentException if the two lists are of different lengths
     */
    static double onlineWeightedMean(List<Double> values, List<Boolean> online) {
        Objects.requireNonNull(values, "values cannot be null");
        Objects.requireNonNull(online, "online cannot be null");
        if (values.size() != online.size())
            throw new IllegalArgumentException("values and online must be of the same length");
        List<Double> counted = new java.util.ArrayList<>();
        for (int index = 0; index < values.size(); index++)
            if (online.get(index)) counted.add(values.get(index));
        return counted.isEmpty() ? Double.NaN : mean(counted);
    }

    /**
     * The recorded power of one observation, as the published generating rule defines it.
     *
     * <p>Deliberately above what the linear model computes from the same fraction, by the ratings
     * times {@code 0.05}, so a result standing in for an observation is visible rather than
     * plausible.
     *
     * @param idleWatts the idle rating of the model
     * @param maxWatts the maximum rating of the model
     * @param utilization the recorded fraction
     * @return the recorded power, rounded to hundredths
     */
    static double recordedWatts(double idleWatts, double maxWatts, double utilization) {
        return new BigDecimal(idleWatts)
                .add(new BigDecimal(maxWatts).subtract(new BigDecimal(idleWatts), EXACT)
                        .multiply(new BigDecimal(utilization).add(new BigDecimal("0.05"), EXACT), EXACT), EXACT)
                .setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * The recorded fraction of one observation, as the published generating rule defines it.
     *
     * @param base the fraction base of the room
     * @param serverIndex the index of the server in declaration order, from zero
     * @param sampleIndex the index of the sample, from zero
     * @return the recorded fraction
     */
    static double recordedUtilization(double base, int serverIndex, int sampleIndex) {
        return new BigDecimal(base).add(BigDecimal.valueOf(serverIndex % 14), EXACT)
                .add(BigDecimal.valueOf(3L * sampleIndex), EXACT)
                .divide(BigDecimal.valueOf(100L), EXACT).doubleValue();
    }
}

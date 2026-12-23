package com.cpz.sim.datacenter.factory;

import java.time.Duration;
import java.util.Objects;

/**
 * Which archive period a confirmed tick belongs to, and what that period spans.
 *
 * <h2>The convention</h2>
 * <p>A tick is an <b>instant</b>, the end of the step it completed, and an instant on a boundary
 * has to fall on one side of it. This package puts it on the earlier one: period {@code i} covers
 * the half-open interval {@code (i * length, (i + 1) * length]}, so the tick that lands exactly on
 * the end of an hour closes that hour instead of opening the next.
 *
 * <p>With one-minute ticks and one-hour periods that gives period {@code h} the ticks
 * {@code [60h + 1, 60h + 60]}: period 0 is ticks 1 to 60 and period 1 starts at tick 61. The
 * obvious {@code tick / 60} is wrong on every multiple of 60 and would send tick 60 looking in
 * period 1.
 *
 * <h2>Exact arithmetic, never a clock</h2>
 * <p>Everything here is {@link Duration} arithmetic on the simulated elapsed time, which is exact.
 * No wall clock is read, no tick count per period is assumed, and nothing divides seconds as
 * doubles. A step that is not a divisor of the period simply puts the ticks where their instants
 * fall, and a step <b>longer</b> than a period leaves periods with no tick at all: those periods
 * have no unit, and no sample is invented for them.
 */
final class SiteArchivePeriod {

    private SiteArchivePeriod() {
        throw new AssertionError("SiteArchivePeriod is a calculator and is not instantiable");
    }

    /**
     * The period a tick belongs to.
     *
     * @param elapsedTime the simulated time at the end of the tick, strictly positive
     * @param length      how long a period lasts
     * @return the zero-based index of the period whose {@code (start, end]} holds that instant
     * @throws IllegalArgumentException if the instant is not positive or the length is not
     */
    static long indexOf(Duration elapsedTime, Duration length) {
        requireUsable(elapsedTime, length);
        long whole = elapsedTime.dividedBy(length);
        Duration remainder = elapsedTime.minus(multiply(length, whole));
        return remainder.isZero() ? whole - 1L : whole;
    }

    /**
     * Where a period starts, exclusive.
     *
     * @param index  the period
     * @param length how long a period lasts
     * @return {@code index * length}
     */
    static Duration startOf(long index, Duration length) {
        requireIndex(index);
        requireLength(length);
        return multiply(length, index);
    }

    /**
     * Where a period ends, inclusive.
     *
     * @param index  the period
     * @param length how long a period lasts
     * @return {@code (index + 1) * length}
     */
    static Duration endOf(long index, Duration length) {
        requireIndex(index);
        requireLength(length);
        return multiply(length, Math.addExact(index, 1L));
    }

    private static void requireUsable(Duration elapsedTime, Duration length) {
        Objects.requireNonNull(elapsedTime, "elapsedTime cannot be null");
        requireLength(length);
        if (elapsedTime.isZero() || elapsedTime.isNegative())
            throw new IllegalArgumentException("only a confirmed tick has a period, and its elapsed"
                    + " time is strictly positive: " + elapsedTime);
    }

    private static void requireLength(Duration length) {
        Objects.requireNonNull(length, "length cannot be null");
        if (length.isZero() || length.isNegative())
            throw new IllegalArgumentException("a period must last a positive time: " + length);
    }

    private static void requireIndex(long index) {
        if (index < 0L) throw new IllegalArgumentException("a period index is >= 0: " + index);
    }

    private static Duration multiply(Duration length, long times) {
        try {
            return length.multipliedBy(times);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("period " + times + " of " + length + " overflows a"
                    + " Duration", overflow);
        }
    }
}

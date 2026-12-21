package com.cpz.sim.datacenter.factory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arithmetic contract of {@link CompensatedSum}: what it recovers, and what it refuses to hide.
 *
 * @author CPZ
 */
class CompensatedSumTest {

    @Test
    void shouldRecoverWhatPlainAdditionRoundsAway() {
        // Each 1e-16 is below half an ulp of 1.0, so plain addition drops both of them. Kept and
        // folded back in, together they are worth a whole ulp.
        CompensatedSum sum = new CompensatedSum();
        sum.add(1.0);
        sum.add(1.0e-16);
        sum.add(1.0e-16);

        assertEquals(Math.nextUp(1.0), sum.total());
        assertEquals(1.0, 1.0 + 1.0e-16 + 1.0e-16, "which is what plain addition would have given");
    }

    @Test
    void shouldReachTheSameTotalWhateverOrderThoseContributionsArriveIn() {
        CompensatedSum large = new CompensatedSum();
        large.add(1.0);
        large.add(1.0e-16);
        large.add(1.0e-16);

        CompensatedSum small = new CompensatedSum();
        small.add(1.0e-16);
        small.add(1.0e-16);
        small.add(1.0);

        assertEquals(Math.nextUp(1.0), large.total());
        assertEquals(Math.nextUp(1.0), small.total());
        // Plain addition does not manage this, which is the whole reason for compensating.
        assertTrue(1.0 + 1.0e-16 + 1.0e-16 != 1.0e-16 + 1.0e-16 + 1.0);
    }

    @Test
    void shouldStayExactOnFiguresThatNeedNoCompensation() {
        CompensatedSum sum = new CompensatedSum();
        sum.add(50_000.0);
        sum.add(5_000.0);
        sum.add(100_000.0);

        assertEquals(155_000.0, sum.total());
        assertEquals(0.0, new CompensatedSum().total(), "and an empty total is a plain zero");
    }

    @Test
    void shouldReportAnOverflowAsAnInfinityAndNeverAsAnAbsence() {
        CompensatedSum sum = new CompensatedSum();
        sum.add(1.0e308);
        sum.add(1.0e308);

        double total = sum.total();
        assertTrue(Double.isInfinite(total), "an overflow is an overflow");
        assertFalse(Double.isNaN(total), "and must never be mistaken for a missing figure");
        assertEquals(Double.POSITIVE_INFINITY, total);
    }

    @Test
    void shouldKeepTheOverflowVisibleHoweverManyFiguresFollowIt() {
        // Without latching, compensating past an overflow subtracts one infinity from another and
        // the total turns into NaN on the next contribution — an overflow reported as an absence.
        CompensatedSum sum = new CompensatedSum();
        sum.add(1.0e308);
        sum.add(1.0e308);
        sum.add(1.0);
        sum.add(2.5);
        sum.add(0.0);

        assertEquals(Double.POSITIVE_INFINITY, sum.total());
        assertFalse(Double.isNaN(sum.total()));
    }

    @Test
    void shouldRefuseAContributionThatIsNotAFigure() {
        CompensatedSum sum = new CompensatedSum();

        assertTrue(assertThrows(IllegalArgumentException.class, () -> sum.add(Double.NaN))
                .getMessage().startsWith("a compensated sum only takes finite contributions"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> sum.add(Double.POSITIVE_INFINITY))
                .getMessage().startsWith("a compensated sum only takes finite contributions"));
        assertEquals(0.0, sum.total(), "and a refused contribution changes nothing");
    }

    @Test
    void shouldGiveTheSameBitsForTheSameContributionsEveryTime() {
        double[] awkward = {0.1, 0.2, 0.3, 1.0e-20, 7.7, 1.0e20, 0.000_000_1, 3.3};

        long first = Double.doubleToRawLongBits(totalOf(awkward));
        for (int run = 0; run < 32; run++)
            assertEquals(first, Double.doubleToRawLongBits(totalOf(awkward)));
    }

    private static double totalOf(double[] values) {
        CompensatedSum sum = new CompensatedSum();
        for (double value : values) sum.add(value);
        return sum.total();
    }
}

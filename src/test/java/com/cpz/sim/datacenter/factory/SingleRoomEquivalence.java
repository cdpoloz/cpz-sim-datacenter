package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Compares two captured steps and names the first field that disagrees.
 *
 * <p>{@link StepSnapshotDump} already prints every field of a step, every derived value and every
 * {@code double} in hexadecimal, so two dumps differ as soon as a single bit differs. What this adds
 * is <em>where</em>: a bare string comparison of two dumps of several hundred lines reports a diff
 * that a reader still has to search. This finds the first differing line and puts it, with its path,
 * at the head of the failure, so a variant, a seed, a room and a tick land on a named field.
 *
 * <p>The dump is compared first and record equality second. They cannot disagree in practice, but if
 * they ever did the dump is the one that says which field moved, so it is the one worth failing on.
 *
 * @author CPZ
 */
final class SingleRoomEquivalence {

    private SingleRoomEquivalence() {
        throw new AssertionError("SingleRoomEquivalence is a static helper and is not instantiable");
    }

    /**
     * Requires two captured steps to be the same value, field by field.
     *
     * @param expected the step the traditional reference recorded
     * @param actual the step the site published
     * @param where variant, seed, room and tick, for the failure message
     */
    static void assertSameStep(DatacenterSimulationStepSnapshot expected,
            DatacenterSimulationStepSnapshot actual, String where) {
        Objects.requireNonNull(where, "where cannot be null");
        String expectedDump = StepSnapshotDump.of(expected);
        String actualDump = StepSnapshotDump.of(actual);
        if (!expectedDump.equals(actualDump))
            assertEquals(expectedDump, actualDump, where + ", first difference at " + firstDifference(
                    expectedDump, actualDump));
        assertEquals(expected, actual, where);
    }

    /** Returns the first line on which two dumps disagree, with both values. */
    static String firstDifference(String expectedDump, String actualDump) {
        List<String> expected = expectedDump.lines().toList();
        List<String> actual = actualDump.lines().toList();
        int shared = Math.min(expected.size(), actual.size());
        for (int line = 0; line < shared; line++)
            if (!expected.get(line).equals(actual.get(line)))
                return "line " + (line + 1) + ": expected '" + expected.get(line) + "', published '"
                        + actual.get(line) + "'";
        if (expected.size() == actual.size()) return "no differing line";
        List<String> longer = expected.size() > actual.size() ? expected : actual;
        return "line " + (shared + 1) + ": only the " + (expected.size() > actual.size() ? "reference"
                + " side" : "published side") + " has '" + longer.get(shared) + "'";
    }
}

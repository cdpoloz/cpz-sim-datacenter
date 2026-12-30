package com.cpz.sim.datacenter.factory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Which observation answers which point, worked out from the rows and the grid alone.
 *
 * <p>This is an <b>oracle</b>, not a second implementation to compare with: it never calls
 * {@link SiteDatasetCoverage}, {@link SiteDatasetPlan}, the importer or any replay source, so an
 * expectation built here cannot inherit a mistake from the code it is used to check. Everything it
 * needs is the list of sample offsets a workbook was written with, the retention the run declares
 * and the three numbers of the grid.
 *
 * <p>It restates the rule of [Multi-room replay] in arithmetic a reader can verify by hand:
 *
 * <ul>
 *   <li>point {@code k} of {@code 1..N} asks for {@code S + (k-1)·Δ} — note {@code k-1}, so the
 *       first point asks for {@code S} itself;</li>
 *   <li>the engine of that same point stands at {@code k·Δ} — note {@code k}, so the two differ by
 *       exactly one step and only coincide, numerically, when {@code Δ} is the unit the offsets are
 *       counted in;</li>
 *   <li>the answer is the <b>latest</b> sample at or before the instant asked for whose age is
 *       <b>strictly</b> below the retention, and which lies inside {@code [coverageStart,
 *       coverageEndExclusive)};</li>
 *   <li>there is no interpolation, no wrapping, no repetition and no implicit zero: a point with no
 *       such sample is simply unanswerable.</li>
 * </ul>
 *
 * <p>Offsets are kept as whole seconds from the coverage start, which is how both the project's own
 * fixtures and the external MS08 workbooks are written, and the arithmetic is done on {@code long}
 * so no rounding of its own can creep in.
 *
 * @author CPZ
 */
final class ReplaySelectionOracle {

    private ReplaySelectionOracle() {
        throw new AssertionError("ReplaySelectionOracle is a static helper and is not instantiable");
    }

    /**
     * What one point of a grid resolves to, or why it does not.
     *
     * @param point the index of the point, from one
     * @param requestedUtc the instant the grid asks for, {@code S + (point-1)·Δ}
     * @param engineElapsed where the engine stands at that point, {@code point·Δ}
     * @param sourceOffsetSeconds the offset of the answering sample, or empty when unanswerable
     * @param ageSeconds how long the answering sample had been held, or empty
     */
    record Point(
            int point,
            Instant requestedUtc,
            Duration engineElapsed,
            OptionalInt sourceOffsetSeconds,
            OptionalInt ageSeconds
    ) {

        /** Whether this point can be answered at all. */
        boolean answerable() {
            return sourceOffsetSeconds.isPresent();
        }

        /** The instant of the answering sample. */
        Instant sourceUtc(Instant coverageStart) {
            return coverageStart.plusSeconds(sourceOffsetSeconds.orElseThrow());
        }
    }

    /**
     * Resolves a whole grid against one room's sampling offsets.
     *
     * @param offsetSeconds the seconds after {@code coverageStart} at which the room was sampled,
     *        in any order; duplicates are allowed and resolve to the same instant
     * @param hold how long one observation stays usable, exclusive
     * @param coverageStart the instant the offsets are measured from
     * @param coverageEndExclusive the instant the declared coverage closes before
     * @param startUtc {@code S}, the first instant the grid asks for
     * @param points {@code N}, how many points the grid has
     * @param step {@code Δ}, the step the whole site advances with
     * @return one entry per point, in order
     *
     * @throws NullPointerException if any reference argument is {@code null}
     * @throws IllegalArgumentException if {@code points} is below one or {@code step} is not positive
     */
    static List<Point> resolve(List<Integer> offsetSeconds, Duration hold, Instant coverageStart,
            Instant coverageEndExclusive, Instant startUtc, int points, Duration step) {
        Objects.requireNonNull(offsetSeconds, "offsetSeconds cannot be null");
        Objects.requireNonNull(hold, "hold cannot be null");
        Objects.requireNonNull(coverageStart, "coverageStart cannot be null");
        Objects.requireNonNull(coverageEndExclusive, "coverageEndExclusive cannot be null");
        Objects.requireNonNull(startUtc, "startUtc cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        if (points < 1) throw new IllegalArgumentException("points must be at least one");
        if (step.isZero() || step.isNegative())
            throw new IllegalArgumentException("step must be positive");

        List<Point> resolved = new ArrayList<>(points);
        for (int point = 1; point <= points; point++) {
            // S + (k-1)Δ for the query, kΔ for the engine: one step apart, deliberately.
            Instant requested = startUtc.plus(step.multipliedBy(point - 1L));
            Duration elapsed = step.multipliedBy(point);
            Optional<Integer> chosen = latestUsable(offsetSeconds, hold, coverageStart,
                    coverageEndExclusive, requested);
            if (chosen.isEmpty()) {
                resolved.add(new Point(point, requested, elapsed, OptionalInt.empty(),
                        OptionalInt.empty()));
                continue;
            }
            long age = Duration.between(coverageStart.plusSeconds(chosen.orElseThrow()), requested)
                    .toSeconds();
            resolved.add(new Point(point, requested, elapsed, OptionalInt.of(chosen.orElseThrow()),
                    OptionalInt.of((int) age)));
        }
        return List.copyOf(resolved);
    }

    /** The latest offset at or before {@code requested} that is still usable there. */
    private static Optional<Integer> latestUsable(List<Integer> offsetSeconds, Duration hold,
            Instant coverageStart, Instant coverageEndExclusive, Instant requested) {
        Integer best = null;
        for (Integer offset : offsetSeconds) {
            Instant sample = coverageStart.plusSeconds(offset);
            // Inside the declared coverage, which bounds replay even when a hold would reach past it.
            if (sample.isBefore(coverageStart) || !sample.isBefore(coverageEndExclusive)) continue;
            // At or before the instant asked for: an exact hit is a hit.
            if (sample.isAfter(requested)) continue;
            // Strictly below the retention, so a sample that is exactly one hold old is already gone.
            if (Duration.between(sample, requested).compareTo(hold) >= 0) continue;
            if (best == null || offset > best) best = offset;
        }
        return Optional.ofNullable(best);
    }

    /**
     * Whether a whole grid is answerable, which is what preparation requires of every room.
     *
     * @param resolved the points this oracle resolved
     * @return {@code true} when every point has an answer
     */
    static boolean fullyCovered(List<Point> resolved) {
        return resolved.stream().allMatch(Point::answerable);
    }

    /**
     * The first point that cannot be answered, which is the one preparation reports.
     *
     * @param resolved the points this oracle resolved
     * @return that point, or empty when the whole grid is covered
     */
    static Optional<Point> firstGap(List<Point> resolved) {
        return resolved.stream().filter(point -> !point.answerable()).findFirst();
    }
}

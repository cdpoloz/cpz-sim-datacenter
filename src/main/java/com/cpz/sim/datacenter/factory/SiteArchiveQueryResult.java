package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.List;
import java.util.Objects;

/**
 * The rows a query found, and an honest account of what it did not.
 *
 * <h2>Why an answer cannot just be a list</h2>
 * <p>An archive is a set of files, and a query over an interval can meet several different kinds
 * of nothing: a unit that was never written, a unit that is there and broken, a period that
 * legitimately held no tick because the step jumped over it, a span the run had not reached yet,
 * and a subject that simply has no rows. A bare list says the same thing in all five cases - it
 * is shorter - and a consumer averaging over it would be averaging over a hole without knowing.
 *
 * <p>So an answer carries what it covered. {@link #complete()} is the single question most callers
 * want; the rest is there for the ones that need to say <b>where</b> the hole is.
 *
 * <h2>What counts as a gap</h2>
 * <p>Every tick of the requested interval that no verified unit backed: {@link #gaps()} is the
 * complement of {@link #covered()} inside what was asked for. A hole at either end counts exactly
 * as much as one in the middle, which is the whole point - an interval that falls entirely inside
 * a missing period has no span on either side of it to be "between", and calling that complete
 * was how an answer with none of its ticks used to pass for whole.
 *
 * <p>A period with no unit is still not a gap by itself: with a step longer than a period, periods
 * with no tick are normal and no file is owed for them. Their neighbours stay tick-contiguous, so
 * the complement finds nothing missing. What is owed is continuity of ticks, not a file per
 * period.
 *
 * <p>{@link #missingBefore()} and {@link #missingAfter()} say <b>why</b> an edge is missing: the
 * interval reaches past the oldest or the newest tick the archive holds, rather than falling into
 * a unit that should have been there. They refine a gap; they no longer stand in for one.
 *
 * @param runId          the run that was asked
 * @param room           the room that was asked
 * @param requested      the interval that was asked for
 * @param rows           the rows found, in ascending tick order
 * @param covered        the spans of ticks a verified unit actually backed, ascending
 * @param gaps           the spans of ticks missing between two covered spans, ascending
 * @param missingBefore  whether the interval starts before the oldest archived tick
 * @param missingAfter   whether the interval ends after the newest archived tick
 * @param defects        units that were in the way and could not be read
 */
record SiteArchiveQueryResult(
        String runId,
        RoomCode room,
        SiteArchiveTickRange requested,
        List<SiteArchiveRow> rows,
        List<SiteArchiveTickRange> covered,
        List<SiteArchiveTickRange> gaps,
        boolean missingBefore,
        boolean missingAfter,
        List<SiteArchiveInspection.Defect> defects
) {

    SiteArchiveQueryResult {
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(requested, "requested cannot be null");
        rows = List.copyOf(Objects.requireNonNull(rows, "rows cannot be null"));
        covered = List.copyOf(Objects.requireNonNull(covered, "covered cannot be null"));
        gaps = List.copyOf(Objects.requireNonNull(gaps, "gaps cannot be null"));
        defects = List.copyOf(Objects.requireNonNull(defects, "defects cannot be null"));
    }

    /**
     * @return whether every tick of the interval was backed by a unit that verified. A missing
     *         edge is a gap like any other, so the edge flags do not need consulting here: they
     *         only say which kind of missing it was
     */
    boolean complete() {
        return gaps.isEmpty() && defects.isEmpty();
    }

    /**
     * @return whether anything at all was found
     */
    boolean isEmpty() {
        return rows.isEmpty();
    }

    /**
     * @return how many ticks of the interval a verified unit backed
     */
    long coveredTickCount() {
        long total = 0L;
        for (SiteArchiveTickRange range : covered) total += range.tickCount();
        return total;
    }

    /**
     * A description of what is missing, for a person deciding whether to trust the rows.
     *
     * @return one line, empty when the answer is complete
     */
    String describeShortfall() {
        if (complete()) return "";
        StringBuilder text = new StringBuilder("the answer for run '").append(runId)
                .append("' room '").append(room.value()).append("' over ticks [")
                .append(requested.firstTickIndex()).append(", ").append(requested.lastTickIndex())
                .append("] is incomplete:");
        if (missingBefore) text.append(" it starts before the oldest tick the archive holds;");
        if (missingAfter) text.append(" it ends after the newest tick the archive holds;");
        if (!gaps.isEmpty()) text.append(" ticks the archive did not cover ").append(gaps)
                .append(';');
        if (!defects.isEmpty()) text.append(" units that could not be read ").append(defects.size())
                .append(';');
        return text.toString();
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What an archive looks like from outside: what is there, what is broken and what is missing.
 *
 * <p>An inspection reads; it repairs nothing, deletes nothing and writes nothing. A leftover
 * temporary file is reported, not removed: it may be the trace of a crash somebody wants to look
 * at, and deciding to delete it is a person's decision, not this code's.
 *
 * @param runId              the run that was inspected
 * @param periodsByRoom      the periods each room has published, ascending
 * @param missingByRoom      the periods of the inspected range each room has <b>not</b> published
 * @param completeSitePeriods the periods every declared room has published and that verified
 * @param defects            the units that could not be read, with the reason
 * @param leftovers          temporary files that were never published
 */
record SiteArchiveInspection(
        String runId,
        Map<RoomCode, List<Long>> periodsByRoom,
        Map<RoomCode, List<Long>> missingByRoom,
        List<Long> completeSitePeriods,
        List<SiteArchiveInspection.Defect> defects,
        List<Path> leftovers
) {

    SiteArchiveInspection {
        Objects.requireNonNull(runId, "runId cannot be null");
        periodsByRoom = Map.copyOf(Objects.requireNonNull(periodsByRoom,
                "periodsByRoom cannot be null"));
        missingByRoom = Map.copyOf(Objects.requireNonNull(missingByRoom,
                "missingByRoom cannot be null"));
        completeSitePeriods = List.copyOf(Objects.requireNonNull(completeSitePeriods,
                "completeSitePeriods cannot be null"));
        defects = List.copyOf(Objects.requireNonNull(defects, "defects cannot be null"));
        leftovers = List.copyOf(Objects.requireNonNull(leftovers, "leftovers cannot be null"));
    }

    /**
     * A unit that is on disk and cannot be trusted.
     *
     * @param path   which file
     * @param reason what is wrong with it, in words
     */
    record Defect(Path path, String reason) {

        Defect {
            Objects.requireNonNull(path, "path cannot be null");
            Objects.requireNonNull(reason, "reason cannot be null");
        }
    }

    /**
     * @return whether everything that was asked about is there and readable
     */
    boolean isClean() {
        if (!defects.isEmpty() || !leftovers.isEmpty()) return false;
        for (List<Long> missing : missingByRoom.values()) if (!missing.isEmpty()) return false;
        return true;
    }
}

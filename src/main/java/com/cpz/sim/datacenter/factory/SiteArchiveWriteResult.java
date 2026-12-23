package com.cpz.sim.datacenter.factory;

import java.util.List;
import java.util.Objects;

/**
 * What one call to the archive did, including the things that are worth saying out loud.
 *
 * <h2>A site period is not available until every room of it is</h2>
 * <p>{@link #completedSitePeriods()} lists the periods for which <b>every declared room</b> has a
 * published unit. A period where four rooms out of five are on disk is not on that list: a
 * consumer reading it as a whole hour of the site would be reading a hole. Rooms publish
 * independently, and that is the point - the site-level statement waits for all of them.
 *
 * <h2>Published, complete and durable are three different things</h2>
 * <p>{@link #durableTickIndex()} is the strongest of the three and the only one that is a
 * promise: the last tick of the continuous prefix of the run that is on the device, names and run
 * configuration included. It is not the last tick written and it is not the end of the last
 * complete period - a period that went down cleanly while an earlier one is still owed moves
 * neither. The sink states it; a caller only has to keep it monotone.
 *
 * @param published            the units written, or found already written, by this call
 * @param completedSitePeriods the periods every declared room has now published, ascending
 * @param warnings             things that did not stop the write and that somebody should read
 * @param durableTickIndex     the last tick of the run that is on the device, zero while none is
 */
record SiteArchiveWriteResult(
        List<SiteArchivePublication> published,
        List<Long> completedSitePeriods,
        List<SiteArchiveWarning> warnings,
        long durableTickIndex
) {

    SiteArchiveWriteResult {
        published = List.copyOf(Objects.requireNonNull(published, "published cannot be null"));
        completedSitePeriods = List.copyOf(Objects.requireNonNull(completedSitePeriods,
                "completedSitePeriods cannot be null"));
        warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings cannot be null"));
        if (durableTickIndex < 0L)
            throw new IllegalArgumentException("durableTickIndex must be >= 0: " + durableTickIndex);
    }

    /** @return a result that says nothing happened */
    static SiteArchiveWriteResult nothing() {
        return new SiteArchiveWriteResult(List.of(), List.of(), List.of(), 0L);
    }

    /**
     * @return whether any warning says the archive cannot promise what it wrote would survive
     */
    boolean durabilityInDoubt() {
        return warnings.stream().anyMatch(SiteArchiveWarning::blocksDurability);
    }

    /** @return whether this call wrote or confirmed anything at all */
    boolean isEmpty() {
        return published.isEmpty() && warnings.isEmpty();
    }
}

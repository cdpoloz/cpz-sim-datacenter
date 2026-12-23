package com.cpz.sim.datacenter.factory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether a run writes an archive to disk, and where.
 *
 * <p>Off is the default and off means off: with {@link #disabled()} there is no directory, no
 * file, no temporary file and no writer thread anywhere. Nothing about the archive can be
 * configured halfway - a policy either names a destination or has none.
 *
 * <p>Turning it on takes an <b>explicit</b> destination. There is no default directory, no path
 * derived from a scenario file and no temporary-directory fallback: the archive writes where it was
 * told and nowhere else, because what it writes is Carlos's data on Carlos's disk.
 *
 * <p>The period is the unit of publication, one simulated hour by default. It is simulated time,
 * not real time, and the arithmetic that assigns ticks to it is in {@link SiteArchivePeriod}.
 *
 * @param root         where the archive is written, empty when it is off
 * @param periodLength how much simulated time one published unit covers
 */
record SiteArchivePolicy(Optional<Path> root, Duration periodLength) {

    /** One simulated hour, which at one minute per tick is 60 ticks. */
    static final Duration DEFAULT_PERIOD_LENGTH = Duration.ofHours(1);

    SiteArchivePolicy {
        Objects.requireNonNull(root, "root cannot be null");
        Objects.requireNonNull(periodLength, "periodLength cannot be null");
        if (periodLength.isZero() || periodLength.isNegative())
            throw new IllegalArgumentException("periodLength must be positive: " + periodLength);
    }

    /**
     * @return a policy that writes nothing anywhere
     */
    static SiteArchivePolicy disabled() {
        return new SiteArchivePolicy(Optional.empty(), DEFAULT_PERIOD_LENGTH);
    }

    /**
     * An archive under an explicit directory, published once per simulated hour.
     *
     * @param root where to write
     * @return the policy
     */
    static SiteArchivePolicy under(Path root) {
        return new SiteArchivePolicy(Optional.of(Objects.requireNonNull(root, "root cannot be null")),
                DEFAULT_PERIOD_LENGTH);
    }

    /**
     * An archive under an explicit directory, published once per period of the given length.
     *
     * @param root         where to write
     * @param periodLength how much simulated time one unit covers
     * @return the policy
     */
    static SiteArchivePolicy under(Path root, Duration periodLength) {
        return new SiteArchivePolicy(Optional.of(Objects.requireNonNull(root, "root cannot be null")),
                periodLength);
    }

    /**
     * @return whether anything is written at all
     */
    boolean enabled() {
        return root.isPresent();
    }
}

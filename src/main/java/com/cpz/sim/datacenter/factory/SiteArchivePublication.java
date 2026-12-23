package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;
import java.util.Objects;

/**
 * One unit that is now on disk, and how it got there.
 *
 * @param room               the room the unit belongs to
 * @param periodIndex        the period it covers
 * @param path               where it was published
 * @param firstTickIndex     the first tick it really holds
 * @param lastTickIndex      the last tick it really holds
 * @param tickCount          how many ticks it holds
 * @param complete           whether the period ran to its end, as opposed to being closed early
 * @param compressedBytes    the size of the published file
 * @param uncompressedBytes  how much text it holds
 * @param alreadyPresent     whether an identical unit was already there and nothing was written
 * @param durabilityConfirmed whether the unit and its name were both pushed to the device. When
 *                           this is {@code false} the bytes are there and the archive cannot
 *                           promise the name would survive a crash, so the tick is not counted as
 *                           durable
 */
record SiteArchivePublication(
        RoomCode room,
        long periodIndex,
        Path path,
        long firstTickIndex,
        long lastTickIndex,
        int tickCount,
        boolean complete,
        long compressedBytes,
        long uncompressedBytes,
        boolean alreadyPresent,
        boolean durabilityConfirmed
) {

    SiteArchivePublication {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(path, "path cannot be null");
        if (periodIndex < 0L) throw new IllegalArgumentException("periodIndex must be >= 0");
        if (tickCount < 1) throw new IllegalArgumentException("a published unit holds at least one"
                + " tick: " + tickCount);
        if (firstTickIndex < 1L || lastTickIndex < firstTickIndex)
            throw new IllegalArgumentException("the tick range must be ordered and start at 1 or"
                    + " later: [" + firstTickIndex + ", " + lastTickIndex + "]");
        if (compressedBytes < 0L || uncompressedBytes < 0L)
            throw new IllegalArgumentException("sizes must be >= 0");
    }
}

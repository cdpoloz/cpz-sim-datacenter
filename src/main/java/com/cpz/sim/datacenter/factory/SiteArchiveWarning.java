package com.cpz.sim.datacenter.factory;

import java.util.Objects;
import java.util.Optional;

/**
 * Something the archive noticed that did not stop it, and that somebody ought to read.
 *
 * <h2>Two different things wearing one word</h2>
 * <p>"Warning" covers both "this will become a problem" and "this already is one, quietly". The
 * kinds below keep them apart, and {@link #blocksDurability()} is the question that matters: a
 * disk that is filling up has not lost anything yet, while a directory entry that could not be
 * synchronised means the archive <b>cannot promise</b> that the unit it just published would still
 * be there after a power cut. The first is news. The second stops that tick from being counted as
 * durable, because saying otherwise would be a promise the archive cannot keep.
 *
 * <p>Nothing here ever deletes, rotates or purges anything. A warning about space is a warning
 * about space.
 *
 * @param kind    what kind of thing happened
 * @param message what happened, in words, for a person reading a log
 * @param path    the file or directory it was about, when it was about one
 */
record SiteArchiveWarning(Kind kind, String message, Optional<String> path) {

    /** What the archive noticed. */
    enum Kind {

        /** The destination is running out of room. Nothing is lost and nothing is deleted. */
        LOW_DISK_SPACE,

        /** The free space of the destination could not be read at all, so nobody can say. */
        SPACE_UNREADABLE,

        /**
         * A unit is on the device and its directory entry could not be synchronised, so its name
         * might not survive a crash. Durability cannot be promised for it.
         */
        DIRECTORY_NOT_SYNCHRONISED
    }

    SiteArchiveWarning {
        Objects.requireNonNull(kind, "kind cannot be null");
        Objects.requireNonNull(message, "message cannot be null");
        Objects.requireNonNull(path, "path cannot be null");
        if (message.isBlank()) throw new IllegalArgumentException("a warning needs something to say");
    }

    /**
     * @param kind    what happened
     * @param message what happened, in words
     * @param path    what it was about
     * @return the warning
     */
    static SiteArchiveWarning about(Kind kind, String message, java.nio.file.Path path) {
        return new SiteArchiveWarning(kind, message,
                Optional.ofNullable(path).map(java.nio.file.Path::toString));
    }

    /**
     * @return whether this says the archive cannot promise what it just wrote would survive
     */
    boolean blocksDurability() {
        return kind == Kind.DIRECTORY_NOT_SYNCHRONISED;
    }
}

package com.cpz.sim.datacenter.factory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The two things the archive asks of the file system that nothing else can make fail on demand.
 *
 * <p>Reading the free space of a destination and synchronising a directory entry are the two
 * operations whose failure matters and that a test cannot provoke by arranging files: one needs a
 * full disk, the other a file system that refuses to open a directory. The seam exists so both can
 * be exercised, and it is internal, like {@code SitePublicationObserver}, never an extension
 * point.
 *
 * <p>{@link #REAL} is what every run uses.
 */
interface SiteArchiveFileSystem {

    /** What the archive uses unless a test says otherwise. */
    SiteArchiveFileSystem REAL = new SiteArchiveFileSystem() { };

    /**
     * How much room is left where a unit is about to be written.
     *
     * @param directory the destination
     * @return the usable bytes the file store reports
     * @throws IOException if it cannot be read
     */
    default long usableBytes(Path directory) throws IOException {
        return Files.getFileStore(directory).getUsableSpace();
    }

    /**
     * Opens a file for reading.
     *
     * <p>Every byte the reader takes off the disk goes through here, so a test can count how many
     * units a query actually opened and prove it did not walk the whole archive.
     *
     * @param file the file to open
     * @return its bytes
     * @throws IOException if it cannot be opened
     */
    default java.io.InputStream newInputStream(Path file) throws IOException {
        return Files.newInputStream(file);
    }

    /**
     * Pushes a directory's own entries to the device, so a name that was just created survives.
     *
     * @param directory the directory to synchronise
     * @throws IOException if it cannot be done
     */
    default void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}

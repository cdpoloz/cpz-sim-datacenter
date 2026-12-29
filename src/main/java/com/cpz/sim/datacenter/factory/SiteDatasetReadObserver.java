package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;

/**
 * Watches the one moment of an import that nothing else can reach: between capturing a workbook's
 * bytes and parsing them.
 *
 * <p>An import reads a file once and then works from that capture alone, so no ordinary test can
 * observe what happens in between — by the time anything is parsed the file on disk no longer
 * matters. This seam exists so that code inside the package can change the file exactly there and
 * prove that the change does not reach the observations or their digest.
 *
 * <p>It is package-private, like {@link SitePublicationObserver} and {@link SiteOperationObserver},
 * and it supplies nothing: an observer cannot provide bytes, replace a capture or alter a
 * diagnostic. It only learns, by value, which room and which file the import is working on.
 *
 * @author CPZ
 */
interface SiteDatasetReadObserver {

    /** The observer every normal path uses, which does nothing at all. */
    SiteDatasetReadObserver NONE = new SiteDatasetReadObserver() { };

    /**
     * Called once the bytes of a workbook have been captured and digested, and before any of them
     * has been parsed.
     *
     * <p>Whatever happens to the file from here on cannot change what this import reads: the
     * capture is already in hand and the parse runs against it.
     *
     * @param room the room whose workbook was captured
     * @param workbook the path it was captured from
     */
    default void afterCapture(RoomCode room, Path workbook) {
    }
}

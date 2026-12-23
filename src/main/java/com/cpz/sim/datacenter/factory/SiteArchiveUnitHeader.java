package com.cpz.sim.datacenter.factory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * What a unit says about itself, read without decompressing the rest of it.
 *
 * <p>A unit's rows are most of its bytes; its header is a few hundred. Deciding whether a unit can
 * hold the ticks a query asks for only needs the header, so the reader stops there and never pays
 * for a unit it is not going to use.
 *
 * @param path           where the unit is
 * @param runId          the run it belongs to
 * @param roomCode       the room it describes
 * @param periodIndex    the period it covers
 * @param firstTickIndex the first tick it holds
 * @param lastTickIndex  the last tick it holds
 * @param tickCount      how many ticks it holds
 * @param complete       whether its period ran to its end
 */
record SiteArchiveUnitHeader(
        Path path,
        String runId,
        String roomCode,
        long periodIndex,
        long firstTickIndex,
        long lastTickIndex,
        int tickCount,
        boolean complete
) {

    SiteArchiveUnitHeader {
        Objects.requireNonNull(path, "path cannot be null");
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
    }

    /**
     * Reads the magic, the run section and the meta section, and stops.
     *
     * @param path   where the unit is, for the messages
     * @param reader the decompressed text of the unit
     * @return what the unit says about itself
     * @throws IOException          if the text cannot be read
     * @throws SiteArchiveException if it is not a unit of this archive or is of another version
     */
    static SiteArchiveUnitHeader read(Path path, BufferedReader reader) throws IOException {
        String magic = reader.readLine();
        String expectedPrefix = "#" + SiteArchiveSchema.MAGIC + " ";
        if (magic == null || !magic.startsWith(expectedPrefix))
            throw new SiteArchiveException(path + " does not start like a unit of this archive");
        int version;
        try {
            version = Integer.parseInt(magic.substring(expectedPrefix.length()).trim());
        } catch (NumberFormatException malformed) {
            throw new SiteArchiveException(path + " does not say which version it is", malformed);
        }
        if (version != SiteArchiveSchema.VERSION)
            throw new SiteArchiveException(path + " is version " + version + " and this reader"
                    + " knows version " + SiteArchiveSchema.VERSION);

        SiteArchiveRow run = null;
        SiteArchiveRow meta = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("#section ")) break;
            String[] parts = line.substring("#section ".length()).split(" ");
            if (parts.length != 2)
                throw new SiteArchiveException(path + " has a malformed section line: " + line);
            SiteArchiveSchema.Section section = SiteArchiveSchema.Section.byName(parts[0])
                    .orElseThrow(() -> new SiteArchiveException(path + " has a section this reader"
                            + " does not know: " + parts[0]));
            int rows = Integer.parseInt(parts[1]);
            reader.readLine();
            List<SiteArchiveRow> read = new java.util.ArrayList<>(Math.max(rows, 0));
            for (int index = 0; index < rows; index++) {
                String row = reader.readLine();
                if (row == null)
                    throw new SiteArchiveException(path + " ends inside " + parts[0]);
                read.add(new SiteArchiveRow(section, SiteArchiveText.fields(row)));
            }
            if (section == SiteArchiveSchema.Section.RUN && read.size() == 1) run = read.get(0);
            if (section == SiteArchiveSchema.Section.META && read.size() == 1) meta = read.get(0);
            // Everything this header needs is in the first two sections; the rest stays compressed.
            if (run != null && meta != null) break;
        }
        if (run == null || meta == null)
            throw new SiteArchiveException(path + " has no run or meta section to read");
        return new SiteArchiveUnitHeader(path, run.text("run_id"), run.text("room_code"),
                meta.whole("period_index"), meta.whole("first_tick_index"),
                meta.whole("last_tick_index"), (int) meta.whole("tick_count"),
                meta.flag("complete"));
    }

    /**
     * @param range a span of ticks
     * @return whether this unit holds any tick of it
     */
    boolean covers(SiteArchiveTickRange range) {
        return new SiteArchiveTickRange(firstTickIndex, Math.max(lastTickIndex, firstTickIndex))
                .overlaps(range);
    }
}

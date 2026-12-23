package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

/**
 * Reads an archive back, and says what it cannot read.
 *
 * <p>Everything here is explicit. There is no cache, no index and no state: each call opens what
 * it needs and closes it. A unit is verified as it is read - its magic, its version, its sections,
 * its column headers and, above all, its <b>row counts</b>, which is what catches a file that was
 * cut short. A unit that does not verify raises rather than returning half of itself.
 *
 * <h2>Hour arithmetic is not division</h2>
 * <p>A query over ticks finds the periods it needs through {@link SiteArchivePeriod}, which puts
 * the instant on the boundary in the period it closes. With one-minute ticks and one-hour periods,
 * tick 60 is in period 0 and tick 61 opens period 1; dividing the index by 60 would send tick 60
 * looking in period 1 and find nothing.
 *
 * <h2>A rack is not a rack code</h2>
 * <p>A rack code is unique inside a <b>column</b>, not inside a room, and a server code is unique
 * inside a room, not inside a site. So every query here is keyed by the whole identity: the room
 * comes from the file's own {@code room_code}, not only from its path, and the column, the rack
 * code and the slot are all matched. Filtering by rack code alone would return every column's
 * rack of that code.
 *
 * @see SiteArchiveWriter
 */
final class SiteArchiveReader {

    private final Path root;
    private final SiteArchiveFileSystem fileSystem;

    /**
     * Opens a reader over an archive.
     *
     * @param root the directory the archive was written under
     */
    SiteArchiveReader(Path root) {
        this(root, SiteArchiveFileSystem.REAL);
    }

    /**
     * Opens a reader whose file system is supplied, which is how a test counts the units a query
     * actually opens.
     *
     * @param root       the directory the archive was written under
     * @param fileSystem what opens the files
     */
    SiteArchiveReader(Path root, SiteArchiveFileSystem fileSystem) {
        this.root = Objects.requireNonNull(root, "root cannot be null");
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem cannot be null");
    }

    /**
     * @return the runs the archive holds, sorted, empty when the directory does not exist
     */
    List<String> runs() {
        return directoryNames(root).stream().map(SiteArchiveLayout::decode).sorted().toList();
    }

    /**
     * The rooms of one run.
     *
     * @param runId the run
     * @return their codes, sorted, empty when the run is not there
     */
    List<RoomCode> rooms(String runId) {
        Path directory = SiteArchiveLayout.runDirectory(root, runId);
        return directoryNames(directory).stream()
                .map(SiteArchiveLayout::decode)
                .sorted()
                .map(RoomCode::new)
                .toList();
    }

    /**
     * The periods one room of one run has published.
     *
     * @param runId the run
     * @param room  the room
     * @return their indices, ascending, empty when the room is not there
     */
    List<Long> periods(String runId, RoomCode room) {
        Path directory = SiteArchiveLayout.roomDirectory(root, runId, room);
        List<Long> periods = new ArrayList<>();
        for (String name : fileNames(directory)) {
            long period = SiteArchiveLayout.periodOf(name);
            if (period >= 0L) periods.add(period);
        }
        periods.sort(Long::compare);
        return List.copyOf(periods);
    }

    /**
     * Reads back the copy of how a run was set up, checking it against its own digest.
     *
     * @param runId the run
     * @return its configuration
     * @throws SiteArchiveException if the run has no configuration on disk, or the one it has no
     *                              longer matches what it says it is
     */
    SiteRunConfiguration readRunConfiguration(String runId) {
        Objects.requireNonNull(runId, "runId cannot be null");
        Path path = SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        if (!Files.isRegularFile(path))
            throw new SiteArchiveException("run '" + runId + "' has no configuration at " + path,
                    Optional.of(path.toString()), null);
        String document;
        try {
            document = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            throw new SiteArchiveException(path + " could not be read",
                    Optional.of(path.toString()), unreadable);
        }
        SiteRunConfiguration configuration = SiteRunConfiguration.parse(document);
        if (!configuration.runId().equals(runId))
            throw new SiteArchiveException(path + " says it belongs to run '"
                    + configuration.runId() + "' and was read as '" + runId + "'",
                    Optional.of(path.toString()), null);
        return configuration;
    }

    /**
     * Whether a run has its configuration on disk.
     *
     * @param runId the run
     * @return {@code true} when the document is there, whatever it holds
     */
    boolean hasRunConfiguration(String runId) {
        Objects.requireNonNull(runId, "runId cannot be null");
        return Files.isRegularFile(SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME));
    }

    /**
     * Reads and verifies one unit.
     *
     * @param runId       the run
     * @param room        the room
     * @param periodIndex the period
     * @return the unit, with every row it holds
     * @throws SiteArchiveException if the unit is not there, is not a unit, is of an unknown
     *                              version, is truncated, or says one thing in its header and
     *                              another in its rows
     */
    SiteArchiveUnit read(String runId, RoomCode room, long periodIndex) {
        Path path = SiteArchiveLayout.unitFile(root, runId, room, periodIndex);
        SiteArchiveUnit unit = parse(path);
        if (!unit.runId().equals(runId))
            throw new SiteArchiveException(path + " says it belongs to run '" + unit.runId()
                    + "' and was read as '" + runId + "'", Optional.of(path.toString()), null);
        if (!unit.room().equals(room))
            throw new SiteArchiveException(path + " says it describes room '" + unit.room().value()
                    + "' and was read as '" + room.value() + "'", Optional.of(path.toString()), null);
        if (unit.periodIndex() != periodIndex)
            throw new SiteArchiveException(path + " says it covers period " + unit.periodIndex()
                    + " and was read as " + periodIndex, Optional.of(path.toString()), null);
        return unit;
    }

    /**
     * Every row the archive holds about one server over an interval of ticks.
     *
     * @param runId          the run
     * @param room           the room the server stands in
     * @param location       its column, rack and slot
     * @param firstTickIndex the first tick of interest, inclusive
     * @param lastTickIndex  the last tick of interest, inclusive
     * @return its rows, in ascending tick order
     */
    SiteArchiveQueryResult serverRows(String runId, RoomCode room, ServerLocation location,
            long firstTickIndex, long lastTickIndex) {
        Objects.requireNonNull(location, "location cannot be null");
        return serverRowsMatching(runId, room, firstTickIndex, lastTickIndex,
                row -> location.column().equals(row.text("column"))
                        && location.rackCode().value().equals(row.text("rack_code"))
                        && location.slot().equals(row.text("slot")));
    }

    /**
     * Every row the archive holds about the servers of one rack over an interval of ticks.
     *
     * @param runId          the run
     * @param room           the room the rack stands in
     * @param rack           its column and code
     * @param firstTickIndex the first tick of interest, inclusive
     * @param lastTickIndex  the last tick of interest, inclusive
     * @return their rows, in ascending tick order and, inside a tick, in the order the unit holds
     */
    SiteArchiveQueryResult serverRowsInRack(String runId, RoomCode room, RackLocation rack,
            long firstTickIndex, long lastTickIndex) {
        Objects.requireNonNull(rack, "rack cannot be null");
        return serverRowsMatching(runId, room, firstTickIndex, lastTickIndex,
                row -> rack.column().equals(row.text("column"))
                        && rack.rackCode().value().equals(row.text("rack_code")));
    }

    /**
     * Every room row of one room over an interval of ticks.
     *
     * @param runId          the run
     * @param room           the room
     * @param firstTickIndex the first tick of interest, inclusive
     * @param lastTickIndex  the last tick of interest, inclusive
     * @return its rows, in ascending tick order
     */
    SiteArchiveQueryResult roomRows(String runId, RoomCode room, long firstTickIndex,
            long lastTickIndex) {
        return rowsMatching(runId, room, SiteArchiveSchema.Section.ROOM_TICK, firstTickIndex,
                lastTickIndex, row -> true);
    }

    /**
     * Looks at a whole run: what is published, what is missing, what is broken and what was left
     * behind.
     *
     * @param runId         the run
     * @param declaredRooms the rooms the run declares, which is what "every room" means
     * @param firstPeriod   the first period of interest
     * @param lastPeriod    the last period of interest
     * @return the inspection
     */
    SiteArchiveInspection inspect(String runId, List<RoomCode> declaredRooms, long firstPeriod,
            long lastPeriod) {
        Objects.requireNonNull(declaredRooms, "declaredRooms cannot be null");
        if (firstPeriod < 0L || lastPeriod < firstPeriod)
            throw new IllegalArgumentException("the period range must be ordered and start at 0 or"
                    + " later: [" + firstPeriod + ", " + lastPeriod + "]");
        Map<RoomCode, List<Long>> periodsByRoom = new LinkedHashMap<>();
        Map<RoomCode, List<Long>> missingByRoom = new LinkedHashMap<>();
        List<SiteArchiveInspection.Defect> defects = new ArrayList<>();
        List<Path> leftovers = new ArrayList<>();
        Map<Long, Integer> roomsByPeriod = new TreeMap<>();

        for (RoomCode room : declaredRooms) {
            Path directory = SiteArchiveLayout.roomDirectory(root, runId, room);
            for (String name : fileNames(directory))
                if (SiteArchiveLayout.isTemporary(name)) leftovers.add(directory.resolve(name));
            List<Long> present = new ArrayList<>();
            for (long period : periods(runId, room)) {
                Path path = SiteArchiveLayout.unitFile(root, runId, room, period);
                try {
                    read(runId, room, period);
                    present.add(period);
                    roomsByPeriod.merge(period, 1, Integer::sum);
                } catch (SiteArchiveException broken) {
                    defects.add(new SiteArchiveInspection.Defect(path, broken.getMessage()));
                }
            }
            periodsByRoom.put(room, List.copyOf(present));
            List<Long> missing = new ArrayList<>();
            for (long period = firstPeriod; period <= lastPeriod; period++)
                if (!present.contains(period)) missing.add(period);
            missingByRoom.put(room, List.copyOf(missing));
        }

        TreeSet<Long> complete = new TreeSet<>();
        roomsByPeriod.forEach((period, count) -> {
            if (count == declaredRooms.size() && !declaredRooms.isEmpty()) complete.add(period);
        });
        return new SiteArchiveInspection(runId, periodsByRoom, missingByRoom, List.copyOf(complete),
                defects, leftovers);
    }

    // Reading a unit

    private SiteArchiveQueryResult serverRowsMatching(String runId, RoomCode room,
            long firstTickIndex, long lastTickIndex,
            java.util.function.Predicate<SiteArchiveRow> matches) {
        return rowsMatching(runId, room, SiteArchiveSchema.Section.SERVER_TICK, firstTickIndex,
                lastTickIndex, matches);
    }

    private SiteArchiveQueryResult rowsMatching(String runId, RoomCode room,
            SiteArchiveSchema.Section section, long firstTickIndex, long lastTickIndex,
            java.util.function.Predicate<SiteArchiveRow> matches) {
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        if (firstTickIndex < 1L || lastTickIndex < firstTickIndex)
            throw new IllegalArgumentException("the tick range must be ordered and start at 1 or"
                    + " later: [" + firstTickIndex + ", " + lastTickIndex + "]");
        SiteArchiveTickRange requested = new SiteArchiveTickRange(firstTickIndex, lastTickIndex);
        List<SiteArchiveInspection.Defect> defects = new ArrayList<>();
        List<Long> present = periods(runId, room);
        if (present.isEmpty())
            return new SiteArchiveQueryResult(runId, room, requested, List.of(), List.of(),
                    List.of(requested), true, true, defects);

        // What the room holds at all, from two header reads rather than from the whole archive.
        Optional<SiteArchiveUnitHeader> oldest = header(runId, room, present.get(0), defects);
        Optional<SiteArchiveUnitHeader> newest =
                header(runId, room, present.get(present.size() - 1), defects);
        boolean missingBefore = oldest.map(h -> firstTickIndex < h.firstTickIndex()).orElse(true);
        boolean missingAfter = newest.map(h -> lastTickIndex > h.lastTickIndex()).orElse(true);

        List<SiteArchiveRow> found = new ArrayList<>();
        List<SiteArchiveTickRange> covered = new ArrayList<>();
        for (long period : relevantPeriods(runId, room, present, requested, defects)) {
            SiteArchiveUnit unit;
            try {
                unit = read(runId, room, period);
            } catch (SiteArchiveException broken) {
                defects.add(new SiteArchiveInspection.Defect(
                        SiteArchiveLayout.unitFile(root, runId, room, period),
                        broken.getMessage()));
                continue;
            }
            if (unit.lastTickIndex() < firstTickIndex || unit.firstTickIndex() > lastTickIndex)
                continue;
            covered.add(new SiteArchiveTickRange(
                    Math.max(unit.firstTickIndex(), firstTickIndex),
                    Math.min(unit.lastTickIndex(), lastTickIndex)));
            for (SiteArchiveRow row : unit.rowsOf(section)) {
                long tick = row.whole("tick_index");
                if (tick < firstTickIndex || tick > lastTickIndex) continue;
                if (matches.test(row)) found.add(row);
            }
        }
        List<SiteArchiveTickRange> merged = merge(covered);
        return new SiteArchiveQueryResult(runId, room, requested, found, merged,
                complementWithin(requested, merged), missingBefore, missingAfter, defects);
    }

    /**
     * Which periods can possibly hold the requested ticks, decided <b>before</b> anything is
     * opened or decompressed.
     *
     * <p>The run configuration gives the step and the period length, and a tick's instant is
     * {@code step * tick}, so the first and last period of an interval are arithmetic. A query
     * over one hour of a year-long archive therefore opens the one or two units it needs and not
     * the eight thousand it does not.
     *
     * <p>Without a configuration - an archive written before there was one, or one whose document
     * is gone - it falls back to reading the <b>headers</b> of the units, which decompresses a few
     * hundred bytes each instead of a whole unit, and keeps the ones whose ticks overlap.
     */
    private List<Long> relevantPeriods(String runId, RoomCode room, List<Long> present,
            SiteArchiveTickRange requested, List<SiteArchiveInspection.Defect> defects) {
        Optional<SiteRunConfiguration> configuration = findRunConfiguration(runId);
        if (configuration.isPresent()) {
            Duration step = configuration.orElseThrow().timeStep();
            Duration length = configuration.orElseThrow().periodLength();
            try {
                long first = SiteArchivePeriod.indexOf(step.multipliedBy(requested.firstTickIndex()),
                        length);
                long last = SiteArchivePeriod.indexOf(step.multipliedBy(requested.lastTickIndex()),
                        length);
                List<Long> relevant = new ArrayList<>();
                for (long period : present) if (period >= first && period <= last) relevant.add(period);
                return List.copyOf(relevant);
            } catch (ArithmeticException | IllegalArgumentException unusable) {
                // An interval so far out that the arithmetic overflows: fall through and look.
            }
        }
        List<Long> relevant = new ArrayList<>();
        for (long period : present) {
            Optional<SiteArchiveUnitHeader> header = header(runId, room, period, defects);
            if (header.isEmpty()) {
                // Unreadable even at the header: it is already a defect, and it may well hold the
                // ticks, so it is kept as a candidate and reported when the full read fails too.
                relevant.add(period);
                continue;
            }
            if (header.orElseThrow().covers(requested)) relevant.add(period);
        }
        return List.copyOf(relevant);
    }

    /** Merges spans that touch or overlap, so only real holes are left between them. */
    private static List<SiteArchiveTickRange> merge(List<SiteArchiveTickRange> spans) {
        if (spans.isEmpty()) return List.of();
        List<SiteArchiveTickRange> sorted = new ArrayList<>(spans);
        sorted.sort(java.util.Comparator.comparingLong(SiteArchiveTickRange::firstTickIndex));
        List<SiteArchiveTickRange> merged = new ArrayList<>();
        long first = sorted.get(0).firstTickIndex();
        long last = sorted.get(0).lastTickIndex();
        for (int index = 1; index < sorted.size(); index++) {
            SiteArchiveTickRange next = sorted.get(index);
            if (last == Long.MAX_VALUE || next.firstTickIndex() <= last + 1L) {
                last = Math.max(last, next.lastTickIndex());
                continue;
            }
            merged.add(new SiteArchiveTickRange(first, last));
            first = next.firstTickIndex();
            last = next.lastTickIndex();
        }
        merged.add(new SiteArchiveTickRange(first, last));
        return List.copyOf(merged);
    }

    /**
     * What the interval asked for and the archive did not give: the complement of the clipped,
     * merged coverage <b>inside the requested range</b>.
     *
     * <p>Taking only the holes <b>between</b> recovered spans needs two spans to see one hole, so
     * an interval that fell entirely inside a missing period, or that ran off the end of the one
     * span that was found, produced no hole at all and the answer called itself complete over
     * ticks it never had. The complement has no such blind spot: a hole at either end counts
     * exactly as much as one in the middle.
     *
     * <p>A period that held no tick because the step jumped over it still owes nothing. Its
     * neighbours are tick-contiguous, so the merge joins them and the complement finds no hole -
     * what is owed is continuity of ticks, not a file per period.
     *
     * <p>Both ends are computed without overflowing: the spans are already clipped to the
     * requested range, and a span that ends at {@link Long#MAX_VALUE} leaves nothing after it to
     * be missing.
     */
    private static List<SiteArchiveTickRange> complementWithin(SiteArchiveTickRange requested,
            List<SiteArchiveTickRange> covered) {
        List<SiteArchiveTickRange> missing = new ArrayList<>();
        long cursor = requested.firstTickIndex();
        for (SiteArchiveTickRange span : covered) {
            if (span.firstTickIndex() > cursor)
                missing.add(new SiteArchiveTickRange(cursor, span.firstTickIndex() - 1L));
            if (span.lastTickIndex() == Long.MAX_VALUE) return List.copyOf(missing);
            cursor = Math.max(cursor, span.lastTickIndex() + 1L);
            if (cursor > requested.lastTickIndex()) return List.copyOf(missing);
        }
        if (cursor <= requested.lastTickIndex())
            missing.add(new SiteArchiveTickRange(cursor, requested.lastTickIndex()));
        return List.copyOf(missing);
    }

    private Optional<SiteRunConfiguration> findRunConfiguration(String runId) {
        try {
            return hasRunConfiguration(runId)
                    ? Optional.of(readRunConfiguration(runId))
                    : Optional.empty();
        } catch (SiteArchiveException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * Reads only what a unit says about itself, stopping before its first row.
     *
     * @param runId   the run
     * @param room    the room
     * @param period  the period
     * @param defects where to record a unit that could not be read even this far
     * @return its header, empty when the unit is unreadable
     */
    private Optional<SiteArchiveUnitHeader> header(String runId, RoomCode room, long period,
            List<SiteArchiveInspection.Defect> defects) {
        Path path = SiteArchiveLayout.unitFile(root, runId, room, period);
        try (InputStream file = fileSystem.newInputStream(path);
                GZIPInputStream gzip = new GZIPInputStream(file);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(gzip, StandardCharsets.UTF_8))) {
            return Optional.of(SiteArchiveUnitHeader.read(path, reader));
        } catch (IOException | RuntimeException unreadable) {
            defects.add(new SiteArchiveInspection.Defect(path, String.valueOf(unreadable)));
            return Optional.empty();
        }
    }

    private SiteArchiveUnit parse(Path path) {
        if (!Files.isRegularFile(path))
            throw new SiteArchiveException("there is no unit at " + path,
                    Optional.of(path.toString()), null);
        try (InputStream file = fileSystem.newInputStream(path);
                GZIPInputStream gzip = new GZIPInputStream(file);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(gzip, StandardCharsets.UTF_8))) {
            return parse(path, reader);
        } catch (java.io.EOFException truncated) {
            throw new SiteArchiveException(path + " stops in the middle: its gzip stream has no"
                    + " end, which is what an interrupted write leaves behind",
                    Optional.of(path.toString()), truncated);
        } catch (java.util.zip.ZipException corrupt) {
            throw new SiteArchiveException(path + " is not a readable gzip stream",
                    Optional.of(path.toString()), corrupt);
        } catch (IOException unreadable) {
            throw new SiteArchiveException(path + " could not be read",
                    Optional.of(path.toString()), unreadable);
        }
    }

    private SiteArchiveUnit parse(Path path, BufferedReader reader) throws IOException {
        String magic = reader.readLine();
        if (magic == null)
            throw new SiteArchiveException(path + " is empty", Optional.of(path.toString()), null);
        String expectedPrefix = "#" + SiteArchiveSchema.MAGIC + " ";
        if (!magic.startsWith(expectedPrefix))
            throw new SiteArchiveException(path + " does not start like a unit of this archive: "
                    + magic, Optional.of(path.toString()), null);
        int version;
        try {
            version = Integer.parseInt(magic.substring(expectedPrefix.length()).trim());
        } catch (NumberFormatException malformed) {
            throw new SiteArchiveException(path + " does not say which version it is: " + magic,
                    Optional.of(path.toString()), malformed);
        }
        if (version != SiteArchiveSchema.VERSION)
            throw new SiteArchiveException(path + " is version " + version + " and this reader"
                    + " knows version " + SiteArchiveSchema.VERSION + "; it will not guess",
                    Optional.of(path.toString()), null);

        Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> sections =
                new EnumMap<>(SiteArchiveSchema.Section.class);
        boolean ended = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if ("#end".equals(line)) {
                ended = true;
                break;
            }
            if (!line.startsWith("#section "))
                throw new SiteArchiveException(path + " has something that is not a section where"
                        + " one was expected: " + line, Optional.of(path.toString()), null);
            String[] parts = line.substring("#section ".length()).split(" ");
            if (parts.length != 2)
                throw new SiteArchiveException(path + " has a malformed section line: " + line,
                        Optional.of(path.toString()), null);
            SiteArchiveSchema.Section section = SiteArchiveSchema.Section.byName(parts[0])
                    .orElseThrow(() -> new SiteArchiveException(path + " has a section this reader"
                            + " does not know: " + parts[0], Optional.of(path.toString()), null));
            int declared;
            try {
                declared = Integer.parseInt(parts[1]);
            } catch (NumberFormatException malformed) {
                throw new SiteArchiveException(path + " does not say how many rows " + parts[0]
                        + " has", Optional.of(path.toString()), malformed);
            }
            sections.put(section, readSection(path, reader, section, declared));
        }
        if (!ended)
            throw new SiteArchiveException(path + " has no end marker, so it was cut short",
                    Optional.of(path.toString()), null);
        return assemble(path, sections);
    }

    private static List<SiteArchiveRow> readSection(Path path, BufferedReader reader,
            SiteArchiveSchema.Section section, int declared) throws IOException {
        String header = reader.readLine();
        if (header == null)
            throw new SiteArchiveException(path + " ends before the header of "
                    + section.sectionName(), Optional.of(path.toString()), null);
        List<String> names = SiteArchiveText.fields(header);
        List<String> expected = new ArrayList<>(section.width());
        for (SiteArchiveSchema.Column column : section.columns()) expected.add(column.name());
        if (!expected.equals(names))
            throw new SiteArchiveException(path + " writes " + section.sectionName() + " with"
                    + " columns this reader does not expect: found " + names + ", expected "
                    + expected, Optional.of(path.toString()), null);
        List<SiteArchiveRow> rows = new ArrayList<>(Math.max(declared, 0));
        for (int index = 0; index < declared; index++) {
            String line = reader.readLine();
            if (line == null)
                throw new SiteArchiveException(path + " declares " + declared + " rows in "
                        + section.sectionName() + " and holds " + index + "; it was cut short",
                        Optional.of(path.toString()), null);
            try {
                rows.add(new SiteArchiveRow(section, SiteArchiveText.fields(line)));
            } catch (IllegalArgumentException malformed) {
                // A row that is not a row of this section means the file does not hold what its
                // header says: a count that is too high walks into the next section line, and a
                // quoted field that was never closed walks off the end.
                throw new SiteArchiveException(path + " has a row in " + section.sectionName()
                        + " that this section cannot hold: " + malformed.getMessage(),
                        Optional.of(path.toString()), malformed);
            }
        }
        return List.copyOf(rows);
    }

    private static SiteArchiveUnit assemble(Path path,
            Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> sections) {
        SiteArchiveRow run = single(path, sections, SiteArchiveSchema.Section.RUN);
        SiteArchiveRow meta = single(path, sections, SiteArchiveSchema.Section.META);
        long periodIndex = meta.whole("period_index");
        int tickCount = (int) meta.whole("tick_count");
        verifyCount(path, sections, SiteArchiveSchema.Section.ROOM_TICK, meta, "room_tick_rows");
        verifyCount(path, sections, SiteArchiveSchema.Section.RACK_TICK, meta, "rack_tick_rows");
        verifyCount(path, sections, SiteArchiveSchema.Section.SERVER_TICK, meta, "server_tick_rows");
        verifyCount(path, sections, SiteArchiveSchema.Section.COOLING_UNIT_TICK, meta,
                "cooling_unit_tick_rows");
        verifyCount(path, sections, SiteArchiveSchema.Section.COOLING_ZONE_TICK, meta,
                "cooling_zone_tick_rows");
        List<SiteArchiveRow> roomRows =
                sections.getOrDefault(SiteArchiveSchema.Section.ROOM_TICK, List.of());
        if (roomRows.size() != tickCount)
            throw new SiteArchiveException(path + " says it holds " + tickCount + " ticks and"
                    + " carries " + roomRows.size() + " room rows",
                    Optional.of(path.toString()), null);
        if (!roomRows.isEmpty()) {
            long first = roomRows.get(0).whole("tick_index");
            long last = roomRows.get(roomRows.size() - 1).whole("tick_index");
            if (first != meta.whole("first_tick_index") || last != meta.whole("last_tick_index"))
                throw new SiteArchiveException(path + " says it covers ticks ["
                        + meta.whole("first_tick_index") + ", " + meta.whole("last_tick_index")
                        + "] and its rows cover [" + first + ", " + last + "]",
                        Optional.of(path.toString()), null);
        }
        Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> tickRows =
                new EnumMap<>(SiteArchiveSchema.Section.class);
        for (Map.Entry<SiteArchiveSchema.Section, List<SiteArchiveRow>> entry : sections.entrySet())
            if (entry.getKey() != SiteArchiveSchema.Section.RUN
                    && entry.getKey() != SiteArchiveSchema.Section.META)
                tickRows.put(entry.getKey(), entry.getValue());
        return new SiteArchiveUnit(
                path,
                run.text("run_id"),
                run.text("site_name"),
                new RoomCode(run.text("room_code")),
                run.whole("room_seed"),
                Duration.ofNanos(run.whole("step_nanos")),
                Duration.ofNanos(run.whole("period_nanos")),
                run.list("declared_rooms"),
                run.list("declared_aisles"),
                periodIndex,
                Duration.ofNanos(meta.whole("period_start_nanos")),
                Duration.ofNanos(meta.whole("period_end_nanos")),
                meta.whole("first_tick_index"),
                meta.whole("last_tick_index"),
                tickCount,
                meta.flag("complete"),
                tickRows);
    }

    private static SiteArchiveRow single(Path path,
            Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> sections,
            SiteArchiveSchema.Section section) {
        List<SiteArchiveRow> rows = sections.get(section);
        if (rows == null || rows.size() != 1)
            throw new SiteArchiveException(path + " must carry exactly one " + section.sectionName()
                    + " row and carries " + (rows == null ? "none" : rows.size()),
                    Optional.of(path.toString()), null);
        return rows.get(0);
    }

    private static void verifyCount(Path path,
            Map<SiteArchiveSchema.Section, List<SiteArchiveRow>> sections,
            SiteArchiveSchema.Section section, SiteArchiveRow meta, String column) {
        int declared = (int) meta.whole(column);
        int found = sections.getOrDefault(section, List.of()).size();
        if (declared != found)
            throw new SiteArchiveException(path + " declares " + declared + " rows in "
                    + section.sectionName() + " and carries " + found,
                    Optional.of(path.toString()), null);
    }

    // The file system

    private static List<String> directoryNames(Path directory) {
        if (!Files.isDirectory(directory)) return List.of();
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream)
                if (Files.isDirectory(entry)) names.add(entry.getFileName().toString());
        } catch (IOException unreadable) {
            throw new SiteArchiveException("the archive could not list " + directory,
                    Optional.of(directory.toString()), unreadable);
        }
        return names;
    }

    private static List<String> fileNames(Path directory) {
        if (!Files.isDirectory(directory)) return List.of();
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream)
                if (Files.isRegularFile(entry)) names.add(entry.getFileName().toString());
        } catch (IOException unreadable) {
            throw new SiteArchiveException("the archive could not list " + directory,
                    Optional.of(directory.toString()), unreadable);
        }
        names.sort(String::compareTo);
        return names;
    }
}

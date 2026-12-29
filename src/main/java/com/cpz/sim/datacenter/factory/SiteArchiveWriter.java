package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Writes the archive of one run: one gzipped CSV unit per room and per period.
 *
 * <p>This is the synchronous core. It is handed confirmed, immutable publications and it writes
 * them; it starts no thread, owns no queue and knows nothing about the coordinator. It is not
 * thread-safe and expects one caller at a time.
 *
 * <h2>What it remembers between calls</h2>
 * <p>One open block per room, and one entry per period that is not <b>settled</b> yet: a period
 * is settled when every declared room has published its unit and no directory entry is still
 * owed. A settled period is dropped the moment it settles - it cannot change again, and
 * remembering it once per period would grow a map for the length of the run.
 *
 * <h2>What it holds while a period is open</h2>
 * <p>One open block per room, holding the <b>publications themselves</b> - its own references, not
 * borrowed from any window - plus their ticks. A block is therefore
 * {@code periodLength / timeStep} publications per room at most, and it is released the moment the
 * period is published. The writer never reaches back into a window to ask for a tick again: a
 * snapshot that has been evicted from memory everywhere else is still here if this block has not
 * been published yet.
 *
 * <h2>Publishing is atomic or it did not happen</h2>
 * <ol>
 *   <li>the unit is written to {@code period-NNNNNN.csv.gz.tmp} <b>in the destination directory</b>,
 *       so the move that follows stays inside one file system and can be atomic;</li>
 *   <li>the gzip stream is finished and closed, which is what writes its trailer - a file whose
 *       trailer is missing is a truncated file, and the reader says so;</li>
 *   <li>the file descriptor is synchronised, so the bytes are on the device and not only in a
 *       page cache;</li>
 *   <li>the temporary file is moved onto its final name with {@code ATOMIC_MOVE};</li>
 *   <li>the directory itself is synchronised, so the new name survives too.</li>
 * </ol>
 * <p>A reader therefore sees a unit that is whole or no unit at all, never half of one.
 *
 * <h2>Offering the same publication twice</h2>
 * <p>A tick is taken in two passes: first every period this tick ended is published, then the tick
 * is added to every room's block, which cannot fail. So a failure leaves no room holding the tick
 * and the next attempt writes it exactly once.
 *
 * <h2>Writing the same period twice</h2>
 * <p>A retry is allowed and does nothing twice. If the unit is already there, its content is read
 * back and compared with what this call would write; identical means success, and the publication
 * says {@code alreadyPresent}. Different means the archive is being asked to put two different
 * things under one name, which it refuses: the file that was already there is <b>kept</b>, and the
 * caller gets a {@link SiteArchiveException}. Nothing valid is ever overwritten.
 *
 * <h2>Space</h2>
 * <p>Before writing, the free space of the destination is compared with the size of what is about
 * to be written. If there is less than about ten more units' worth, the result carries a warning.
 * A warning is all it is: nothing is deleted, nothing is rotated and nothing is purged, now or
 * ever. The files in the archive are Carlos's.
 *
 * <h2>What it will not promise</h2>
 * <p>A unit whose directory entry could not be synchronised is reported as published and
 * <b>not</b> as durable: the bytes are on the device and the archive cannot say the name would
 * survive a crash. {@link SiteArchivePublication#durabilityConfirmed()} carries that.
 *
 * <p>From those answers this writer states one number, {@link SiteArchiveWriteResult#durableTickIndex()}:
 * the last tick of the <b>continuous prefix</b> of settled periods, and nothing beyond it. Three
 * things are deliberately not enough to move that number:
 * <ul>
 *   <li>a later period going down cleanly, while an earlier one is still owed - a prefix with a
 *       hole in it is not a prefix;</li>
 *   <li>finding a unit already on disk with exactly the right bytes - being visible is not the
 *       same as having had its name pushed to the device, so a unit that is confirmed by content
 *       is synchronised again before it counts;</li>
 *   <li>the units of a period being down while the <b>run configuration</b> beside them is not.
 *       A unit nobody can reproduce is not a durable record of anything, so until that one file
 *       and its directory entry are on the device the run has no durable prefix at all.</li>
 * </ul>
 *
 * <p>An owed directory entry is <b>retried</b>, at the start of every call and again on close,
 * until it succeeds. One successful synchronisation of a directory clears everything that
 * directory owed, because what is pushed to the device is the directory's whole set of entries
 * and not one name of it.
 *
 * @see SiteArchiveReader
 * @see SiteArchiveSchema
 */
final class SiteArchiveWriter implements SiteArchiveSink {

    /** How many more units' worth of free space the destination should have before a warning. */
    private static final int SPACE_MARGIN_UNITS = 10;

    /**
     * How many unsettled periods are followed at once.
     *
     * <p>In a healthy run this is one, the period being rotated out. It only grows while periods
     * are left owing something, and a run that owes for ever must not grow a map for ever.
     *
     * <p>Reaching it is not a reason to stop following periods: a period nobody follows is a
     * period nobody can ever promise, and writing one is writing something the archive cannot
     * account for. So the writer tries once more to settle what is owed, and if it still cannot
     * make room it <b>stops before writing</b>, with the controlled failure of D11: the unit is
     * not written, the open blocks are kept, the publication stays at the head of the queue and
     * the owner is told at its next barrier. Settling the obligation and retrying picks the run
     * up exactly where it stopped.
     */
    static final int UNSETTLED_PERIOD_LIMIT = 1024;

    /** How many warnings of a failed call are carried over to the next result. */
    private static final int CARRIED_WARNING_LIMIT = 64;

    private static final String NEW_LINE = "\n";

    private final DatacenterSiteDefinition site;
    private final SiteArchiveFileSystem fileSystem;
    private final SiteSeriesIdentity identity;
    private final RoomSeedPolicy seedPolicy;
    private final SiteArchivePolicy policy;

    /**
     * The observations this run replays, when it replays any, so the run configuration can say
     * which datasets drove it. Only their identities, modes, retentions and digests are written:
     * never a workbook and never the path one was read from.
     */
    private SiteDatasetImport datasets;

    /**
     * The configuration the run was <b>given</b>, which is what the run configuration records, as
     * opposed to {@link #site}, the effective copy the rooms were actually assembled from. They
     * are the same object unless a replay plan substituted a mode somewhere.
     */
    private DatacenterSiteDefinition declaredSite;
    private final Map<RoomCode, OpenBlock> openByRoom = new LinkedHashMap<>();
    private final NavigableMap<Long, PeriodProgress> unsettledPeriods = new TreeMap<>();
    private final List<SiteArchiveWarning> carriedWarnings = new ArrayList<>();
    private final Set<RoomCode> warnedRooms = new LinkedHashSet<>();
    private final int unsettledPeriodLimit;
    private long lastOfferedTickIndex;
    private long durableTickIndex;
    private long droppedCarriedWarnings;
    private boolean configurationPublished;
    private boolean configurationDurable;
    private boolean configurationWarned;
    private boolean closing;
    private boolean closed;

    /**
     * Opens a writer for one run.
     *
     * @param identity   the names of the run, which every unit repeats
     * @param seedPolicy the seeds the rooms were built from, so a unit says how to reproduce it
     * @param policy     where to write and how long a period lasts
     */
    SiteArchiveWriter(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy) {
        this(site, identity, seedPolicy, policy, SiteArchiveFileSystem.REAL);
    }

    /**
     * Opens a writer for a run that replays recorded observations.
     *
     * @param site       the declaration the run was assembled from
     * @param identity   the names of the run, which every unit repeats
     * @param seedPolicy the seeds the rooms were built from
     * @param policy     where to write and how long a period lasts
     * @param datasets   the observations the run replays, or {@code null} when it replays none
     */
    SiteArchiveWriter(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy, SiteDatasetImport datasets) {
        this(site, site, identity, seedPolicy, policy, datasets);
    }

    /**
     * Opens a writer for a run whose effective configuration differs from the one it was given.
     *
     * @param declaredSite the configuration the run was given, recorded as the declaration
     * @param site         the effective copy the rooms were assembled from
     * @param identity     the names of the run, which every unit repeats
     * @param seedPolicy   the seeds the rooms were built from
     * @param policy       where to write and how long a period lasts
     * @param datasets     the observations the run replays, or {@code null} when it replays none
     */
    SiteArchiveWriter(DatacenterSiteDefinition declaredSite, DatacenterSiteDefinition site,
            SiteSeriesIdentity identity, RoomSeedPolicy seedPolicy, SiteArchivePolicy policy,
            SiteDatasetImport datasets) {
        this(site, identity, seedPolicy, policy, SiteArchiveFileSystem.REAL);
        this.declaredSite = declaredSite;
        this.datasets = datasets;
    }

    /**
     * Opens a writer whose file system is supplied, which is how the two operations that cannot be
     * made to fail by arranging files are exercised.
     *
     * @param site       the declaration the run was assembled from
     * @param identity   the names of the run, which every unit repeats
     * @param seedPolicy the seeds the rooms were built from
     * @param policy     where to write and how long a period lasts
     * @param fileSystem what answers the free space and synchronises a directory
     */
    SiteArchiveWriter(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy,
            SiteArchiveFileSystem fileSystem) {
        this(site, identity, seedPolicy, policy, fileSystem, UNSETTLED_PERIOD_LIMIT);
    }

    /**
     * Opens a writer that follows fewer unsettled periods than a run would, which is how the
     * controlled stop of a saturated writer is reached in a test without a thousand periods.
     *
     * @param site                 the declaration the run was assembled from
     * @param identity             the names of the run
     * @param seedPolicy           the seeds the rooms were built from
     * @param policy               where to write and how long a period lasts
     * @param fileSystem           what answers the free space and synchronises a directory
     * @param unsettledPeriodLimit how many unsettled periods to follow at once, {@code >= 1}
     */
    SiteArchiveWriter(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy,
            SiteArchiveFileSystem fileSystem, int unsettledPeriodLimit) {
        if (unsettledPeriodLimit < 1)
            throw new IllegalArgumentException("a writer follows at least one unsettled period: "
                    + unsettledPeriodLimit);
        this.unsettledPeriodLimit = unsettledPeriodLimit;
        this.site = Objects.requireNonNull(site, "site cannot be null");
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem cannot be null");
        this.identity = Objects.requireNonNull(identity, "identity cannot be null");
        this.seedPolicy = Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        this.policy = Objects.requireNonNull(policy, "policy cannot be null");
    }

    /**
     * @return whether this writer writes anything at all
     */
    @Override
    public boolean enabled() {
        return policy.enabled();
    }

    /**
     * @return where this run's units are written, empty when the archive is off
     */
    Optional<Path> runDirectory() {
        return policy.root().map(root -> SiteArchiveLayout.runDirectory(root, identity.runId()));
    }

    /**
     * Takes one confirmed publication and publishes whatever periods it closed.
     *
     * @param snapshot the publication of a confirmed tick of this run
     * @return what was written, if anything
     * @throws SiteArchiveException  if a unit could not be published
     * @throws IllegalStateException if the writer is closed
     */
    @Override
    public SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot cannot be null");
        if (closed || closing)
            throw new IllegalStateException("this archive writer is closed");
        if (!policy.enabled()) return SiteArchiveWriteResult.nothing();
        SimulationTick tick = snapshot.tick();
        if (tick.index() <= lastOfferedTickIndex)
            throw new IllegalArgumentException("an archive only moves forward: the last tick offered"
                    + " was " + lastOfferedTickIndex + " and this one is " + tick.index());
        if (!identity.timeStep().equals(tick.deltaTime()))
            throw new IllegalArgumentException("the snapshot advances at " + tick.deltaTime()
                    + " and the run at " + identity.timeStep() + "; they are not the same run");
        long period = SiteArchivePeriod.indexOf(tick.elapsedTime(), policy.periodLength());

        Map<RoomCode, DatacenterSimulationStepSnapshot> steps = new LinkedHashMap<>();
        for (RoomCode room : identity.roomCodes())
            steps.put(room, snapshot.findRoom(room)
                    .orElseThrow(() -> new IllegalArgumentException("the publication of tick "
                            + tick.index() + " has no room '" + room.value() + "'")));

        // Two passes, so that offering the same publication again after a failure cannot write a
        // tick twice. The first pass closes the periods this tick ended and forgets each block as
        // soon as it is on disk; the second adds the tick, and it cannot fail. A retry therefore
        // finds the rooms that did publish with no open block at all - nothing to publish again -
        // and the room that failed with its block still open, which is exactly what has to be
        // written. Not one room has the tick until every room has published what it owed.
        List<SiteArchivePublication> published = new ArrayList<>();
        List<SiteArchiveWarning> warnings = takeCarriedWarnings();
        try {
            // Whatever a previous call could not push to the device is tried again first, so an
            // obligation that is already gone does not hold the durable prefix back one more tick.
            retryOwedDirectorySyncs();
            for (RoomCode room : identity.roomCodes()) {
                OpenBlock block = openByRoom.get(room);
                if (block == null || block.periodIndex == period) continue;
                published.add(publish(room, block, completes(block), warnings));
                openByRoom.remove(room);
            }
        } catch (RuntimeException failure) {
            // The rooms that did publish before this one failed said things worth reading, and
            // they are not thrown away with the call: the next result carries them.
            carry(warnings);
            throw failure;
        }
        for (RoomCode room : identity.roomCodes())
            openByRoom.computeIfAbsent(room, key -> new OpenBlock(period))
                    .add(tick, steps.get(room));
        lastOfferedTickIndex = tick.index();
        List<Long> complete = completedSitePeriods(published);
        advanceDurablePrefix();
        return new SiteArchiveWriteResult(published, complete, warnings, durableTickIndex);
    }

    /**
     * Publishes whatever is still open, however short, and closes the writer.
     *
     * <p>Calling it again does nothing. A period closed this way is published with
     * {@code complete = false}, so a reader can tell an hour that ran out from an hour that was
     * cut short.
     *
     * @return what the last publication wrote
     * @throws SiteArchiveException if a unit could not be published
     */
    @Override
    public SiteArchiveWriteResult closeAndFlush() {
        if (closed || !policy.enabled()) {
            closed = true;
            return SiteArchiveWriteResult.nothing();
        }
        // From here on no new tick is taken, whether or not this call manages to finish.
        closing = true;
        List<SiteArchivePublication> published = new ArrayList<>();
        List<SiteArchiveWarning> warnings = takeCarriedWarnings();
        SiteArchiveException firstFailure = null;
        retryOwedDirectorySyncs();
        for (RoomCode room : List.copyOf(openByRoom.keySet())) {
            OpenBlock block = openByRoom.get(room);
            try {
                published.add(publish(room, block, completes(block), warnings));
                // Removed only once it is on disk. A room that published is not offered again by a
                // later attempt, and a room that did not keeps everything it was holding.
                openByRoom.remove(room);
            } catch (SiteArchiveException failure) {
                // Every room gets its chance to become durable; the first failure is the one
                // reported, and the rest are reported beside it.
                if (firstFailure == null) firstFailure = failure;
                else firstFailure.addSuppressed(failure);
            }
        }
        if (firstFailure != null) {
            // Not closed. The blocks that could not be written are still here, and this writer can
            // be asked again once whatever stopped it is gone. Marking it closed would turn the
            // next attempt into a silent no-op over data nobody ever wrote.
            carry(warnings);
            throw firstFailure;
        }
        closed = true;
        List<Long> complete = completedSitePeriods(published);
        advanceDurablePrefix();
        return new SiteArchiveWriteResult(published, complete, warnings, durableTickIndex);
    }

    /**
     * Asks again for every directory entry still owed, writing nothing at all.
     *
     * <p>Allowed on a closed writer, and that is the point: once the last period has been
     * published there is nothing left to write and a name may still be owed, so this is how the
     * owner settles it. No unit is written, no block is touched and no period is published, so it
     * is idempotent by construction.
     *
     * @return where this writer stands now, with its durable prefix and anything worth saying
     */
    @Override
    public SiteArchiveWriteResult retryDurability() {
        if (!policy.enabled()) return SiteArchiveWriteResult.nothing();
        List<SiteArchiveWarning> warnings = takeCarriedWarnings();
        retryOwedDirectorySyncs();
        advanceDurablePrefix();
        return new SiteArchiveWriteResult(List.of(), List.of(), warnings, durableTickIndex);
    }

    /**
     * Whether a block covers its whole period.
     *
     * <p>A period is complete when a tick lands exactly on its end, and that is a question about
     * instants rather than about how the block came to be closed. A block rotated out by the next
     * tick is usually complete and a block closed early usually is not, but neither is a rule: a
     * step that skips periods rotates out blocks that stop short, and a run that ends exactly on
     * the hour closes a block that is whole.
     *
     * @param block the block about to be published
     * @return whether its last tick is the last instant of its period
     */
    private boolean completes(OpenBlock block) {
        return block.reaches(SiteArchivePeriod.endOf(block.periodIndex, policy.periodLength()));
    }

    /**
     * @return the periods whose block is still open, by room, for a report
     */
    Map<RoomCode, Long> openPeriods() {
        Map<RoomCode, Long> open = new LinkedHashMap<>();
        openByRoom.forEach((room, block) -> open.put(room, block.periodIndex));
        return Map.copyOf(open);
    }

    // Publishing

    private SiteArchivePublication publish(RoomCode room, OpenBlock block, boolean complete,
            List<SiteArchiveWarning> warnings) {
        // Before anything is written, and never after: a unit of a period this writer could not
        // follow would be a unit it could never account for.
        requireRoomToFollow(block.periodIndex);
        Path root = policy.root().orElseThrow();
        Path directory = SiteArchiveLayout.roomDirectory(root, identity.runId(), room);
        Path target = SiteArchiveLayout.unitFile(root, identity.runId(), room, block.periodIndex);
        Counts counts = block.counts();
        try {
            Files.createDirectories(directory);
        } catch (IOException failure) {
            throw new SiteArchiveException("the archive could not create " + directory,
                    Optional.of(directory.toString()), failure);
        }
        // Before the first unit of the run and never after it. A unit on disk with no record of
        // how the run was set up is a unit nobody can reproduce, so the configuration going down
        // is part of what makes the run durable rather than something written alongside it.
        publishConfiguration(root, warnings);

        if (Files.exists(target))
            return confirmExisting(room, block, complete, counts, directory, target, warnings);

        Path temporary = SiteArchiveLayout.temporaryFile(root, identity.runId(), room,
                block.periodIndex);
        long uncompressed;
        try {
            uncompressed = writeTemporary(temporary, room, block, complete, counts);
        } catch (IOException failure) {
            deleteQuietly(temporary);
            throw new SiteArchiveException("the archive could not write " + temporary,
                    Optional.of(temporary.toString()), failure);
        }
        warnOnSpace(directory, uncompressed, warnings);
        long compressed;
        try {
            compressed = Files.size(temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            deleteQuietly(temporary);
            throw new SiteArchiveException("the archive could not publish " + target,
                    Optional.of(target.toString()), failure);
        }
        boolean synchronised = syncRoomDirectory(room, directory, target, warnings);
        remember(room, block.periodIndex, block.lastTick(), synchronised);
        return new SiteArchivePublication(room, block.periodIndex, target, block.firstTick(),
                block.lastTick(), block.size(), complete, compressed, uncompressed, false,
                synchronised);
    }

    /**
     * Writes the copy of how this run was set up, once, before the first unit of the run.
     *
     * <p>Atomic like a unit: a temporary file in the same directory, synchronised, moved onto its
     * name, and the directory synchronised after it. Writing it again is allowed and does nothing
     * twice, by the same rule units follow - identical content is a success and different content
     * is a refusal that keeps what is already there.
     *
     * <p>Writing it is not the end of it. Until the run directory's own entry has been pushed to
     * the device, this file might not be there after a crash, and a run whose configuration is
     * missing is a run nobody can reproduce from what is beside it. So the synchronisation is
     * <b>kept</b> rather than discarded, it is retried on every later call until it succeeds, and
     * no tick of the run counts as durable before it does. The warning is said once: repeating it
     * on every tick would push everything else out of a bounded window.
     *
     * @param root     where the archive lives
     * @param warnings where to add anything worth saying that did not stop the write
     */
    private void publishConfiguration(Path root, List<SiteArchiveWarning> warnings) {
        if (configurationDurable) return;
        Path directory = SiteArchiveLayout.runDirectory(root, identity.runId());
        Path target = directory.resolve(SiteRunConfiguration.FILE_NAME);
        if (!configurationPublished) {
            String document = SiteRunConfiguration
                    .of(declaredSite == null ? site : declaredSite, site, identity, seedPolicy,
                            policy, datasets)
                    .document();
            byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
            try {
                Files.createDirectories(directory);
                if (Files.exists(target)) {
                    byte[] found = Files.readAllBytes(target);
                    if (!Arrays.equals(bytes, found))
                        throw new SiteArchiveException("a different run configuration is already at "
                                + target + "; the archive keeps what is there, because two runs"
                                + " cannot share one name", Optional.of(target.toString()), null);
                } else {
                    Path temporary = directory.resolve(SiteRunConfiguration.FILE_NAME + ".tmp");
                    try (FileOutputStream file = new FileOutputStream(temporary.toFile())) {
                        file.write(bytes);
                        file.flush();
                        file.getFD().sync();
                    }
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                }
            } catch (IOException failure) {
                throw new SiteArchiveException("the archive could not write the run configuration"
                        + " at " + target, Optional.of(target.toString()), failure);
            }
            configurationPublished = true;
        }
        // Found already written counts as written and not as synchronised: this writer did not
        // see that name reach the device, so it asks for it again like any other entry it owes.
        if (configurationWarned) {
            configurationDurable = syncQuietly(directory);
            return;
        }
        configurationDurable = syncDirectory(directory, target, warnings);
        configurationWarned = !configurationDurable;
    }

    /**
     * Accepts a unit that is already on disk, after proving it is the same unit and asking for its
     * name again.
     *
     * <p>Identical content proves nobody is being asked to put two different things under one
     * name. It proves nothing about durability: this writer never saw that directory entry reach
     * the device, and the call that wrote it may well be the one that died before it could. So
     * the directory is synchronised here as it is for a unit written now, and what that
     * synchronisation answers is what the publication reports.
     */
    private SiteArchivePublication confirmExisting(RoomCode room, OpenBlock block, boolean complete,
            Counts counts, Path directory, Path target, List<SiteArchiveWarning> warnings) {
        byte[] expected = digestOf(room, block, complete, counts);
        byte[] found;
        try {
            found = digestOfFile(target);
        } catch (IOException failure) {
            throw new SiteArchiveException("a unit is already at " + target + " and could not be"
                    + " read back to see whether it is the same one",
                    Optional.of(target.toString()), failure);
        }
        if (!Arrays.equals(expected, found))
            throw new SiteArchiveException("a different unit is already at " + target + "; the"
                    + " archive keeps what is there and writes nothing, because two different"
                    + " contents cannot share one name", Optional.of(target.toString()), null);
        long compressed;
        try {
            compressed = Files.size(target);
        } catch (IOException unreadable) {
            compressed = 0L;
        }
        boolean synchronised = syncRoomDirectory(room, directory, target, warnings);
        remember(room, block.periodIndex, block.lastTick(), synchronised);
        return new SiteArchivePublication(room, block.periodIndex, target, block.firstTick(),
                block.lastTick(), block.size(), complete, compressed, 0L, true, synchronised);
    }

    private long writeTemporary(Path temporary, RoomCode room, OpenBlock block, boolean complete,
            Counts counts) throws IOException {
        // The chain is built by hand rather than with nested try-with-resources, because closing
        // the gzip stream would close the file descriptor underneath it and there would be nothing
        // left to synchronise. The order below is the one the durability of a unit depends on:
        // write everything, finish the gzip stream so its trailer is there, push the bytes down to
        // the file, and only then synchronise the descriptor. The outer resource still closes the
        // file if the encoding throws, and the half-written temporary file is deleted by the
        // caller.
        try (FileOutputStream file = new FileOutputStream(temporary.toFile())) {
            BufferedOutputStream buffered = new BufferedOutputStream(file, 1 << 16);
            GZIPOutputStream gzip = new GZIPOutputStream(buffered);
            CountingOutputStream measured = new CountingOutputStream(gzip);
            Writer writer = new OutputStreamWriter(measured, StandardCharsets.UTF_8);
            write(writer, room, block, complete, counts);
            writer.flush();
            gzip.finish();
            buffered.flush();
            file.getFD().sync();
            return measured.count();
        }
    }

    private void write(Writer writer, RoomCode room, OpenBlock block, boolean complete,
            Counts counts) throws IOException {
        writer.write("#" + SiteArchiveSchema.MAGIC + " " + SiteArchiveSchema.VERSION + NEW_LINE);
        writeSection(writer, SiteArchiveSchema.Section.RUN, List.of(runRow(room)));
        writeSection(writer, SiteArchiveSchema.Section.META,
                List.of(metaRow(block, complete, counts)));
        Map<SiteArchiveSchema.Section, List<List<String>>> rows = block.encode();
        for (SiteArchiveSchema.Section section : List.of(
                SiteArchiveSchema.Section.ROOM_TICK,
                SiteArchiveSchema.Section.RACK_TICK,
                SiteArchiveSchema.Section.SERVER_TICK,
                SiteArchiveSchema.Section.COOLING_UNIT_TICK,
                SiteArchiveSchema.Section.COOLING_ZONE_TICK))
            writeSection(writer, section, rows.getOrDefault(section, List.of()));
        writer.write("#end" + NEW_LINE);
    }

    private static void writeSection(Writer writer, SiteArchiveSchema.Section section,
            List<List<String>> rows) throws IOException {
        writer.write("#section " + section.sectionName() + " " + rows.size() + NEW_LINE);
        List<String> header = new ArrayList<>(section.width());
        for (SiteArchiveSchema.Column column : section.columns()) header.add(column.name());
        writer.write(SiteArchiveText.line(header));
        writer.write(NEW_LINE);
        for (List<String> row : rows) {
            if (row.size() != section.width())
                throw new IllegalStateException("section " + section.sectionName() + " takes "
                        + section.width() + " columns and a row carries " + row.size());
            writer.write(SiteArchiveText.line(row));
            writer.write(NEW_LINE);
        }
    }

    private List<String> runRow(RoomCode room) {
        List<String> aisles = identity.aisleCodes(room);
        List<String> rooms = new ArrayList<>(identity.roomCount());
        for (RoomCode declared : identity.roomCodes()) rooms.add(declared.value());
        return List.of(
                identity.runId(),
                identity.siteName(),
                room.value(),
                Long.toString(seedPolicy.seedFor(room)),
                Long.toString(identity.timeStep().toNanos()),
                Long.toString(policy.periodLength().toNanos()),
                SiteArchiveText.list(rooms),
                SiteArchiveText.list(aisles));
    }

    private List<String> metaRow(OpenBlock block, boolean complete, Counts counts) {
        return List.of(
                Integer.toString(SiteArchiveSchema.VERSION),
                Long.toString(block.periodIndex),
                Long.toString(SiteArchivePeriod.startOf(block.periodIndex, policy.periodLength())
                        .toNanos()),
                Long.toString(SiteArchivePeriod.endOf(block.periodIndex, policy.periodLength())
                        .toNanos()),
                Long.toString(block.firstTick()),
                Long.toString(block.lastTick()),
                Integer.toString(block.size()),
                SiteArchiveText.flag(complete),
                Integer.toString(counts.roomRows()),
                Integer.toString(counts.rackRows()),
                Integer.toString(counts.serverRows()),
                Integer.toString(counts.coolingUnitRows()),
                Integer.toString(counts.coolingZoneRows()));
    }

    // Retry, space and durability

    private byte[] digestOf(RoomCode room, OpenBlock block, boolean complete, Counts counts) {
        try (DigestOutputStream digesting = new DigestOutputStream(OutputStream.nullOutputStream(),
                sha256());
                Writer writer = new OutputStreamWriter(digesting, StandardCharsets.UTF_8)) {
            write(writer, room, block, complete, counts);
            writer.flush();
            return digesting.getMessageDigest().digest();
        } catch (IOException impossible) {
            throw new SiteArchiveException("the archive could not encode the unit of room '"
                    + room.value() + "' period " + block.periodIndex, impossible);
        }
    }

    private static byte[] digestOfFile(Path path) throws IOException {
        MessageDigest digest = sha256();
        try (java.io.InputStream file = Files.newInputStream(path);
                GZIPInputStream gzip = new GZIPInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = gzip.read(buffer)) > 0) digest.update(buffer, 0, read);
        }
        return digest.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is required to compare two units", missing);
        }
    }

    private void warnOnSpace(Path directory, long bytes, List<SiteArchiveWarning> warnings) {
        long usable;
        try {
            usable = fileSystem.usableBytes(directory);
        } catch (IOException | RuntimeException unreadable) {
            warnings.add(SiteArchiveWarning.about(SiteArchiveWarning.Kind.SPACE_UNREADABLE,
                    "the archive could not read the free space at " + directory + ": " + unreadable,
                    directory));
            return;
        }
        spaceWarning(directory, usable, bytes).ifPresent(warnings::add);
    }

    /**
     * Decides whether the free space of a destination is worth mentioning.
     *
     * <p>Separated from reading the free space so the decision can be exercised without a full
     * disk. It is a <b>warning</b> and never a refusal: the archive does not delete, rotate or
     * purge anything to make room, now or ever.
     *
     * @param directory where the unit is going
     * @param usable    how many bytes the file store says are free
     * @param bytes     how big the unit is, uncompressed
     * @return the warning, empty when there is comfortably enough room
     */
    static Optional<SiteArchiveWarning> spaceWarning(Path directory, long usable, long bytes) {
        long wanted;
        try {
            wanted = Math.multiplyExact(bytes, (long) SPACE_MARGIN_UNITS);
        } catch (ArithmeticException enormous) {
            wanted = Long.MAX_VALUE;
        }
        if (usable >= wanted) return Optional.empty();
        return Optional.of(SiteArchiveWarning.about(SiteArchiveWarning.Kind.LOW_DISK_SPACE,
                "the archive has " + usable + " bytes of free space at " + directory
                        + " and a unit of this run takes about " + bytes + " bytes of text; nothing"
                        + " will be deleted to make room, because the archive never purges",
                directory));
    }

    /**
     * Synchronises the directory so the new name survives a crash too.
     *
     * <p>A failure here is <b>reported, not raised</b>. The unit itself was already synchronised
     * and then moved, so it is on the device under its final name; what is in question is only
     * whether that name would survive a power cut in the next instants. Turning that into a
     * publication failure would make the caller believe the tick was lost when it was not.
     */
    private boolean syncDirectory(Path directory, Path target,
            List<SiteArchiveWarning> warnings) {
        try {
            fileSystem.syncDirectory(directory);
            return true;
        } catch (IOException | RuntimeException unsupported) {
            warnings.add(SiteArchiveWarning.about(
                    SiteArchiveWarning.Kind.DIRECTORY_NOT_SYNCHRONISED,
                    "the archive published " + target + " and could not synchronise its directory "
                            + directory + ", so the file is on the device and its name may not be: "
                            + unsupported, target));
            return false;
        }
    }

    /**
     * Synchronises a room's directory and says so the first time it will not.
     *
     * <p>A room that owes a name owes it once, however many periods pile up behind it. Saying it
     * again on every period would fill a bounded window with one sentence and push out everything
     * else the owner has to read, so the obligation is kept in the writer and the warning is said
     * once - again only if the directory fails anew after having worked.
     *
     * @param room      the room whose directory this is
     * @param directory the directory to synchronise
     * @param target    the unit whose name is in question
     * @param warnings  where to say it, the first time
     * @return whether the name is on the device
     */
    private boolean syncRoomDirectory(RoomCode room, Path directory, Path target,
            List<SiteArchiveWarning> warnings) {
        if (warnedRooms.contains(room)) {
            boolean synchronised = syncQuietly(directory);
            if (synchronised) warnedRooms.remove(room);
            return synchronised;
        }
        boolean synchronised = syncDirectory(directory, target, warnings);
        if (!synchronised) warnedRooms.add(room);
        return synchronised;
    }

    /**
     * Asks for a directory entry again, saying nothing either way.
     *
     * @param directory the directory to synchronise
     * @return whether it is now on the device
     */
    private boolean syncQuietly(Path directory) {
        try {
            fileSystem.syncDirectory(directory);
            return true;
        } catch (IOException | RuntimeException stillRefused) {
            return false;
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException | RuntimeException ignored) {
            // A leftover temporary file is reported by the reader's inspection; failing here would
            // replace the real failure with this one.
        }
    }

    private void remember(RoomCode room, long periodIndex, long lastTickIndex,
            boolean synchronised) {
        PeriodProgress progress = unsettledPeriods.get(periodIndex);
        if (progress == null) {
            // requireRoomToFollow ran before a single byte of this period was written, so there is
            // room here by construction. If there ever were not, writing it would be worse than
            // refusing it.
            if (unsettledPeriods.size() >= unsettledPeriodLimit)
                throw new IllegalStateException("the writer published period " + periodIndex
                        + " without room to follow it; this must never happen");
            progress = new PeriodProgress();
            unsettledPeriods.put(periodIndex, progress);
        }
        progress.published.add(room);
        progress.lastTickIndex = Math.max(progress.lastTickIndex, lastTickIndex);
        if (synchronised) progress.owed.remove(room);
        else progress.owed.add(room);
    }

    /**
     * Makes sure this period can be followed before any of it is written.
     *
     * <p>A period already being followed costs nothing new. A period that is not, when the writer
     * is already following as many as it may, is the moment of truth: it asks the device once more
     * for everything it is owed, which is the only thing that can free a slot, and settles
     * whatever that unblocks. If room appears, the run carries on as if nothing had happened.
     *
     * <p>If it does not, the writer stops here, before writing. That is the controlled stop of
     * D11 and not the ordinary wait of D9: the queue is not full, the owner is not being asked to
     * wait, and what is wrong will not pass on its own. Everything is kept - the open blocks, the
     * units already on disk and the publication at the head of the queue - and a retry after the
     * obligation is settled continues from exactly here.
     *
     * @param periodIndex the period about to be published
     * @throws SiteArchiveException if this writer cannot follow it
     */
    private void requireRoomToFollow(long periodIndex) {
        if (hasRoomToFollow(periodIndex)) return;
        retryOwedDirectorySyncs();
        advanceDurablePrefix();
        if (hasRoomToFollow(periodIndex)) return;
        throw new SiteArchiveException("the archive is already following " + unsettledPeriodLimit
                + " periods that have not settled, the oldest being period "
                + unsettledPeriods.firstKey() + ", and cannot follow period " + periodIndex
                + " as well; nothing of it is written. The device is owed "
                + owedDirectorySyncCount() + " directory entries, and the run continues from here"
                + " once they are on it", Optional.empty(), null);
    }

    private boolean hasRoomToFollow(long periodIndex) {
        return unsettledPeriods.containsKey(periodIndex)
                || unsettledPeriods.size() < unsettledPeriodLimit;
    }

    /**
     * Asks again for every directory entry that is still owed.
     *
     * <p>A synchronisation that failed is an obligation, not a lost cause: the bytes are on the
     * device and only the name is in question, so asking again is both safe and the only way the
     * run ever becomes durable after a transient refusal. It is done once per directory, because
     * synchronising a directory pushes all of its entries and not the one that prompted it, which
     * is why one success clears every period that directory owed.
     *
     * <p>A retry says nothing: the first failure was already reported, and repeating it on every
     * call would fill a bounded window with one sentence. What the owner reads instead is that
     * the durable point has not moved.
     */
    private void retryOwedDirectorySyncs() {
        Optional<Path> maybeRoot = policy.root();
        if (maybeRoot.isEmpty()) return;
        Path root = maybeRoot.orElseThrow();
        if (configurationPublished && !configurationDurable)
            configurationDurable = syncQuietly(
                    SiteArchiveLayout.runDirectory(root, identity.runId()));
        Set<RoomCode> owed = new LinkedHashSet<>();
        for (PeriodProgress progress : unsettledPeriods.values()) owed.addAll(progress.owed);
        for (RoomCode room : owed) {
            if (!syncQuietly(SiteArchiveLayout.roomDirectory(root, identity.runId(), room)))
                continue;
            for (PeriodProgress progress : unsettledPeriods.values()) progress.owed.remove(room);
            // It worked, so a failure after this one is news again and will be said.
            warnedRooms.remove(room);
        }
    }

    /**
     * Moves the durable point over the settled periods that follow it, and stops at the first one
     * that is not.
     *
     * <p>The point is a <b>prefix</b>: every tick up to it is on the device. So the walk is from
     * the lowest period still being tracked upwards and it ends at the first period that is
     * missing a room or owing a name, however many whole periods are waiting behind it. A period
     * that settles is dropped, which is what keeps the map the size of what is unfinished rather
     * than the size of the run.
     */
    private void advanceDurablePrefix() {
        // Without the configuration on the device nothing of this run can be reproduced, so the
        // run has no durable prefix at all, however many units are down.
        if (!configurationDurable) return;
        while (!unsettledPeriods.isEmpty()) {
            Map.Entry<Long, PeriodProgress> lowest = unsettledPeriods.firstEntry();
            PeriodProgress progress = lowest.getValue();
            if (!isWhole(progress) || !progress.owed.isEmpty()) return;
            durableTickIndex = Math.max(durableTickIndex, progress.lastTickIndex);
            unsettledPeriods.pollFirstEntry();
        }
    }

    private boolean isWhole(PeriodProgress progress) {
        return progress.published.size() == identity.roomCount()
                && progress.published.containsAll(identity.roomCodes());
    }

    private List<SiteArchiveWarning> takeCarriedWarnings() {
        if (carriedWarnings.isEmpty()) return new ArrayList<>();
        List<SiteArchiveWarning> carried = new ArrayList<>(carriedWarnings);
        carriedWarnings.clear();
        return carried;
    }

    private void carry(List<SiteArchiveWarning> warnings) {
        for (SiteArchiveWarning warning : warnings) {
            carriedWarnings.add(warning);
            if (carriedWarnings.size() > CARRIED_WARNING_LIMIT) {
                carriedWarnings.remove(0);
                droppedCarriedWarnings++;
            }
        }
    }

    /**
     * @return how many warnings of failed calls were dropped rather than carried, which is only
     *         ever more than zero in a run that keeps failing
     */
    long droppedCarriedWarningCount() {
        return droppedCarriedWarnings;
    }

    /**
     * @return the last tick of the continuous prefix that is on the device, zero while the run has
     *         none
     */
    long durableTickIndex() {
        return durableTickIndex;
    }

    /**
     * @return whether the copy of how this run was set up is on the device, name included
     */
    boolean configurationDurable() {
        return configurationDurable;
    }

    /**
     * @return how many directory entries this writer still owes the device, counted by room and
     *         by the run directory
     */
    int owedDirectorySyncCount() {
        Set<RoomCode> owed = new LinkedHashSet<>();
        for (PeriodProgress progress : unsettledPeriods.values()) owed.addAll(progress.owed);
        return owed.size() + (configurationPublished && !configurationDurable ? 1 : 0);
    }

    /**
     * Which periods every declared room has now published, and the only place that bookkeeping is
     * released.
     *
     * <p>A period that every room has published will never change again: it is whole, and nothing
     * further can be learned by remembering which rooms published it. Its entry is dropped here,
     * which is what keeps the map from growing once per period for the whole run. What stays is
     * one entry per period some room still owes, and those are exactly the ones a retry needs in
     * order to know when the period finally becomes whole.
     *
     * <p>So the bound is <b>the number of unfinished periods</b>, not the length of the run. In a
     * healthy run that is one, the period being rotated out; after a partial failure it is one per
     * period whose rooms did not all get through, and each disappears as soon as it does.
     */
    private List<Long> completedSitePeriods(List<SiteArchivePublication> published) {
        if (published.isEmpty()) return List.of();
        TreeSet<Long> complete = new TreeSet<>();
        for (SiteArchivePublication publication : published) {
            PeriodProgress progress = unsettledPeriods.get(publication.periodIndex());
            if (progress != null && isWhole(progress)) complete.add(publication.periodIndex());
        }
        return List.copyOf(complete);
    }

    /**
     * @return how many periods are still waiting for one of their rooms or for a name to reach the
     *         device, which is what this writer remembers between calls
     */
    int unfinishedPeriodCount() {
        return unsettledPeriods.size();
    }

    /** What one period has published so far, and what it still owes the device. */
    private static final class PeriodProgress {

        private final Set<RoomCode> published = new HashSet<>();
        private final Set<RoomCode> owed = new HashSet<>();
        private long lastTickIndex;
    }

    // The open block

    /** One room's ticks of one period, held as the publications themselves. */
    private static final class OpenBlock {

        private final long periodIndex;
        private final List<SimulationTick> ticks = new ArrayList<>();
        private final List<DatacenterSimulationStepSnapshot> steps = new ArrayList<>();

        private OpenBlock(long periodIndex) {
            this.periodIndex = periodIndex;
        }

        private void add(SimulationTick tick, DatacenterSimulationStepSnapshot step) {
            ticks.add(tick);
            steps.add(step);
        }

        private int size() {
            return ticks.size();
        }

        private long firstTick() {
            return ticks.get(0).index();
        }

        private long lastTick() {
            return ticks.get(ticks.size() - 1).index();
        }

        /**
         * Whether the block runs to the very end of its period.
         *
         * <p>Exact {@link java.time.Duration} arithmetic on the instant of the last tick, never a
         * count of ticks: at one minute a period of one hour ends on tick 60, at ninety seconds on
         * tick 40, and at seven minutes no tick lands on it at all.
         */
        private boolean reaches(java.time.Duration periodEnd) {
            return ticks.get(ticks.size() - 1).elapsedTime().equals(periodEnd);
        }

        private Counts counts() {
            int racks = 0;
            int servers = 0;
            int units = 0;
            int zones = 0;
            for (DatacenterSimulationStepSnapshot step : steps) {
                racks += step.operationalSnapshot().racks().size();
                servers += step.energySnapshot().servers().size();
                units += step.operationalSnapshot().roomCoolingSnapshot()
                        .map(cooling -> cooling.units().size()).orElse(0);
                units += step.operationalSnapshot().rackCoolingSnapshot()
                        .map(cooling -> cooling.units().size()).orElse(0);
                zones += step.operationalSnapshot().roomCoolingSnapshot()
                        .map(cooling -> cooling.zones().size()).orElse(0);
            }
            return new Counts(ticks.size(), racks, servers, units, zones);
        }

        private Map<SiteArchiveSchema.Section, List<List<String>>> encode() {
            Map<SiteArchiveSchema.Section, List<List<String>>> rows = new LinkedHashMap<>();
            for (int index = 0; index < ticks.size(); index++)
                SiteArchiveEncoder.append(rows, ticks.get(index), steps.get(index));
            return rows;
        }
    }

    private record Counts(int roomRows, int rackRows, int serverRows, int coolingUnitRows,
            int coolingZoneRows) {
    }

    /** Counts the bytes that reach the gzip stream, which is the size of the text. */
    private static final class CountingOutputStream extends java.io.FilterOutputStream {

        private long count;

        private CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int value) throws IOException {
            out.write(value);
            count++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
            count += length;
        }

        private long count() {
            return count;
        }
    }

}

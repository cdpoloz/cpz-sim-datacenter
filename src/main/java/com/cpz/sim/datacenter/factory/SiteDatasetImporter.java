package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackCoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.CustomerDatasetValidator;
import com.cpz.sim.datacenter.dataset.DatasetBinding;
import com.cpz.sim.datacenter.dataset.DatasetIssue;
import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.dataset.ServerDatasetReplay;
import com.cpz.sim.datacenter.dataset.XlsxCustomerDatasetLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Reads every workbook a run names, checks it, and hands back observations that can be replayed.
 *
 * <p>This is the whole of the disk side of a run, and it happens <b>once</b>, before anything is
 * assembled. Every replayed room is examined, whatever the ones before it did, so a run with
 * problems in two rooms is told about both; only when nothing at all is left unresolved does an
 * import exist. A refused import leaves no room started, no engine built and no file open.
 *
 * <h2>Four questions, kept apart</h2>
 * <ol>
 *   <li><b>Read.</b> Can these bytes be opened and parsed as a {@code 0.1-proposed} workbook?</li>
 *   <li><b>Link.</b> Is this the workbook the run said it would be? The run declares
 *       {@code datasetId} and, when it wants it checked, {@code partId}, and those are compared
 *       with what the file says. They are written down before the file is opened, so the check is
 *       against an independent expectation and not against the field it is reading.</li>
 *   <li><b>Validation.</b> The dataset's own rules, run by {@link CustomerDatasetValidator} against
 *       a {@link DatasetBinding} built from the declared link, the installed room and that room's
 *       real cooling unit keys. The exchange identity, the version and the room code are checked
 *       there, by the rule that already owns them; nothing is re-checked here with a second rule
 *       that could drift from it.</li>
 *   <li><b>Metric.</b> Does every server sample carry the field this room's effective mode
 *       replays? Every row is checked, including the ones outside the run's own window, because a
 *       hole outside the window is still a hole in the series.</li>
 * </ol>
 * <p>Warnings stop a run exactly as errors do. A sample whose quality is not {@code VALID}, or
 * whose provenance is unresolved, is not an approved observation, and the dataset rules report
 * those as warnings.
 *
 * <h2>The digest describes what was parsed</h2>
 * <p>A digest taken from one read and a dataset parsed from another are two facts about two
 * readings, and no comparison between readings can close the gap: a file that changes and is then
 * put back looks unchanged to any number of re-reads while the parse in the middle saw something
 * else. So the two never come from different readings here. The file is read <b>once</b>, into a
 * private capture; that capture is digested; and that same capture is what gets parsed. From the
 * moment the bytes are in hand the file on disk takes no further part in the import, and the
 * digest is the digest of the observations, not of a file that happened to look right twice.
 *
 * <p>The parser reuses {@link XlsxCustomerDatasetLoader}, which takes a path, so the capture is
 * handed to it as a private temporary copy of itself: created with the restrictive permissions the
 * platform gives a temporary file, read once, and deleted in a {@code finally} whether the parse
 * succeeded or failed. Nothing of that copy is observable afterwards — every diagnostic, every
 * import and the durable archive name the <b>logical</b> workbook the run declared, never the
 * temporary path.
 *
 * <p>The original workbook is never written, moved or copied over, and the loader opens its package
 * read-only and closes it even when the parse fails.
 *
 * <h2>What is not done here</h2>
 * <p>No clock, no tick, no engine, no session and no history: importing produces values. Whether
 * those values actually cover the run's grid is a separate question, and belongs to the step that
 * knows the grid.
 *
 * @author CPZ
 */
final class SiteDatasetImporter {

    /**
     * Watches the moment between capturing a workbook and parsing it; holds nothing and is
     * {@link SiteDatasetReadObserver#NONE} unless a caller inside the package supplied one.
     */
    private final SiteDatasetReadObserver readObserver;

    /** The importer every normal path uses. */
    SiteDatasetImporter() {
        this(SiteDatasetReadObserver.NONE);
    }

    /**
     * An importer whose captures are reported to an observer.
     *
     * <p>Same import in every respect: the observer supplies nothing and changes nothing. It is
     * how code inside the package can alter a file exactly between the capture and the parse, and
     * show that the alteration reaches neither the observations nor the digest.
     *
     * @param readObserver observer notified once each workbook has been captured and digested
     *
     * @throws NullPointerException if {@code readObserver} is {@code null}
     */
    SiteDatasetImporter(SiteDatasetReadObserver readObserver) {
        this.readObserver = Objects.requireNonNull(readObserver, "readObserver cannot be null");
    }

    /** What examining one room produced: the import, or the reasons there is none. */
    record RoomAttempt(Optional<RoomDatasetImport> imported, List<SiteDatasetImportIssue> diagnostics) {

        RoomAttempt {
            Objects.requireNonNull(imported, "imported cannot be null");
            diagnostics = List.copyOf(Objects.requireNonNull(diagnostics, "diagnostics cannot be null"));
        }
    }

    /**
     * Imports every workbook this run names.
     *
     * @param plan the run to import for
     * @param site the declaration the run is written against, naming exactly the plan's rooms
     * @param models the built model of each room, used to check the observed identities against
     *        what is actually installed
     * @return the imported rooms, one per replayed room and none for a synthetic one
     *
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if the plan and the site do not name the same rooms, or if a
     *         replayed room has no model
     * @throws SiteDatasetImportException if anything at all was left unresolved, carrying every
     *         diagnostic of every room
     */
    SiteDatasetImport importAll(SiteDatasetPlan plan, DatacenterSiteDefinition site,
            Map<RoomCode, Datacenter> models) {
        Objects.requireNonNull(plan, "plan cannot be null");
        Objects.requireNonNull(models, "models cannot be null");
        plan.requireRoomsOf(site);

        Map<RoomCode, DatacenterDefinition> definitions = new LinkedHashMap<>();
        for (RoomScopedDatacenterDefinition room : site.rooms())
            definitions.put(room.roomCode(), room.definition());

        Map<RoomCode, RoomDatasetImport> imported = new LinkedHashMap<>();
        List<SiteDatasetImportIssue> diagnostics = new ArrayList<>();
        for (Map.Entry<RoomCode, RoomDatasetSource> entry : plan.sourcesByRoom().entrySet()) {
            if (!(entry.getValue() instanceof ReplayRoomSource source)) continue;
            RoomCode room = entry.getKey();
            Datacenter model = models.get(room);
            if (model == null)
                throw new IllegalArgumentException("no model was supplied for replayed room '"
                        + room.value() + "'");
            RoomAttempt attempt = importRoom(room, source, definitions.get(room), model);
            diagnostics.addAll(attempt.diagnostics());
            attempt.imported().ifPresent(value -> imported.put(room, value));
        }
        if (!diagnostics.isEmpty()) throw new SiteDatasetImportException(diagnostics);
        return new SiteDatasetImport(plan, imported);
    }

    /**
     * Reads one room's workbook from disk and examines it.
     *
     * @param room the room this workbook belongs to
     * @param source what the run declared about it
     * @param definition that room's declaration, for its real cooling unit keys
     * @param model that room's built model
     * @return the import, or the reasons there is none
     */
    RoomAttempt importRoom(RoomCode room, ReplayRoomSource source,
            DatacenterDefinition definition, Datacenter model) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(source, "source cannot be null");
        Path workbook = source.workbook();

        // One reading, and the only one. Everything below works from these bytes.
        byte[] captured;
        try {
            captured = Files.readAllBytes(workbook);
        } catch (IOException | RuntimeException unreadable) {
            return failed(SiteDatasetImportIssue.caused(SiteDatasetImportPhase.READ, room, workbook,
                    "the workbook could not be read", unreadable));
        }
        String sha256 = sha256(captured);
        readObserver.afterCapture(room, workbook);

        CustomerDataset dataset;
        try {
            dataset = parse(captured);
        } catch (IOException | RuntimeException unparsable) {
            return failed(SiteDatasetImportIssue.caused(SiteDatasetImportPhase.READ, room, workbook,
                    "the workbook is not a readable 0.1-proposed dataset", unparsable));
        }

        return examine(room, source, definition, model, dataset, sha256);
    }

    /**
     * Parses a capture through the production loader, which needs a path.
     *
     * <p>The capture is written to a temporary file of its own and that file is what the loader
     * opens, so the bytes parsed are the bytes digested and nothing else. The copy is deleted in a
     * {@code finally}, whether the parse succeeded or failed, and its path never leaves this
     * method: it appears in no diagnostic, no import and no archived document.
     *
     * @param captured the bytes that were read and digested
     * @return the observations they hold
     *
     * @throws IOException if the temporary copy cannot be created, written or opened
     * @throws RuntimeException propagated from the loader when the bytes are not a readable
     *         {@code 0.1-proposed} workbook
     */
    private static CustomerDataset parse(byte[] captured) throws IOException {
        // createTempFile is the platform's own private-by-default temporary: on POSIX it is owner
        // read/write, which is what keeps a customer's observations out of a shared directory.
        Path copy = Files.createTempFile("cpz-sim-datacenter-dataset-", ".xlsx");
        try {
            Files.write(copy, captured);
            return new XlsxCustomerDatasetLoader().load(copy);
        } finally {
            Files.deleteIfExists(copy);
        }
    }

    /**
     * Checks an already parsed workbook: its link, its rules and its authoritative metric.
     *
     * <p>Separate from reading on purpose. It is the half that has no file in it, so it can be
     * exercised on observations built in memory, and it is the half every content rule lives in.
     *
     * @param room the room this workbook belongs to
     * @param source what the run declared about it
     * @param definition that room's declaration, for its real cooling unit keys
     * @param model that room's built model
     * @param dataset the parsed observations
     * @param sha256 the digest of the bytes they were parsed from
     * @return the import, or the reasons there is none
     */
    RoomAttempt examine(RoomCode room, ReplayRoomSource source,
            DatacenterDefinition definition, Datacenter model, CustomerDataset dataset,
            String sha256) {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(source, "source cannot be null");
        Objects.requireNonNull(model, "model cannot be null");
        Objects.requireNonNull(dataset, "dataset cannot be null");
        Path workbook = source.workbook();
        RoomDatasetBinding declared = source.binding();
        List<SiteDatasetImportIssue> diagnostics = new ArrayList<>();

        // Link: what the run said this file would be, against what it says it is.
        link(diagnostics, room, workbook, "datasetId", declared.datasetId(),
                dataset.metadata().get("datasetId"));
        declared.partId().ifPresent(part ->
                link(diagnostics, room, workbook, "partId", part, dataset.metadata().get("partId")));

        // Validation: the dataset's own rules, against the declared link and the installed room.
        DatasetBinding binding = new DatasetBinding(declared.configurationId(),
                declared.configurationVersion(), room.value(), model, coolingUnitKeys(definition));
        List<DatasetIssue> reported = new CustomerDatasetValidator().validate(dataset, binding);
        diagnostics.addAll(reported.stream()
                .map(issue -> SiteDatasetImportIssue.from(room, workbook, issue))
                .sorted(BY_SOURCE_LOCATION)
                .toList());

        // Metric: the one field this room's mode replays, on every server row there is.
        String metric = source.mode() == DatacenterDataInputMode.POWER_DRIVEN
                ? "electricalPowerWatts" : "utilizationFraction";
        for (DatasetRow row : dataset.rows("ServerSamples"))
            if (row.number(metric) == null)
                diagnostics.add(new SiteDatasetImportIssue(SiteDatasetImportPhase.METRIC, room,
                        workbook, DatasetIssue.Severity.ERROR, Optional.of(row.sheet()),
                        OptionalInt.of(row.excelRow()), Optional.of(metric),
                        "every server sample must supply " + metric + " for this replay source",
                        Optional.empty(), Optional.empty()));

        if (!diagnostics.isEmpty()) return new RoomAttempt(Optional.empty(), diagnostics);

        // The selection itself. It re-applies the same rules rather than trusting the checks above,
        // and anything it still refuses is reported here instead of escaping as an exception.
        ServerDatasetReplay replay;
        try {
            replay = new ServerDatasetReplay(dataset, binding, source.maximumHold());
        } catch (RuntimeException refused) {
            return failed(SiteDatasetImportIssue.caused(SiteDatasetImportPhase.VALIDATION, room,
                    workbook, "the observations cannot be replayed as a bounded server series",
                    refused));
        }
        return new RoomAttempt(Optional.of(new RoomDatasetImport(room, workbook, declared,
                source.mode(), source.maximumHold(), sha256, dataset, replay)), List.of());
    }

    /** Compares one declared value with the metadata field it names, without reading it first. */
    private static void link(List<SiteDatasetImportIssue> diagnostics, RoomCode room, Path workbook,
            String field, String expected, Object found) {
        if (expected.equals(found)) return;
        diagnostics.add(new SiteDatasetImportIssue(SiteDatasetImportPhase.LINK, room, workbook,
                DatasetIssue.Severity.ERROR, Optional.of("Dataset"), OptionalInt.empty(),
                Optional.of(field),
                "the run declared " + field + " '" + expected + "' and the workbook carries "
                        + (found == null ? "nothing" : "'" + found + "'"),
                Optional.empty(), Optional.empty()));
    }

    /**
     * The cooling identities a room actually installs, in the {@code unitType:unitCode} form the
     * dataset rules look up.
     *
     * <p>Taken from the declaration and from nothing else: a room with no cooling section declares
     * no key, and an observation of a unit it does not install is reported rather than admitted.
     */
    private static Set<String> coolingUnitKeys(DatacenterDefinition definition) {
        Set<String> keys = new LinkedHashSet<>();
        if (definition == null) return keys;
        CoolingConfigDefinition cooling = definition.cooling();
        if (cooling != null) {
            if (cooling.supplyUnits() != null)
                cooling.supplyUnits().forEach(unit -> keys.add("SUPPLY:" + unit.code()));
            if (cooling.exhaustUnits() != null)
                cooling.exhaustUnits().forEach(unit -> keys.add("EXHAUST:" + unit.code()));
        }
        RackCoolingConfigDefinition rack = definition.rackCooling();
        if (rack != null && rack.units() != null)
            rack.units().forEach(unit -> keys.add("RACK:" + unit.code()));
        return keys;
    }

    /**
     * A stable order for the diagnostics of one room, independent of how the validator walked it.
     *
     * <p>Sheet, then row, then field, then severity, then message; absent components sort first,
     * because a diagnostic about the dataset as a whole comes before one about a row of it.
     */
    private static final Comparator<SiteDatasetImportIssue> BY_SOURCE_LOCATION =
            Comparator.comparing((SiteDatasetImportIssue issue) -> issue.sheet().orElse(""))
                    .thenComparingInt(issue -> issue.excelRow().orElse(0))
                    .thenComparing(issue -> issue.field().orElse(""))
                    .thenComparing(SiteDatasetImportIssue::severity)
                    .thenComparing(SiteDatasetImportIssue::message);

    private static RoomAttempt failed(SiteDatasetImportIssue issue) {
        return new RoomAttempt(Optional.empty(), List.of(issue));
    }

    private static String sha256(byte[] bytes) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is required to record an imported dataset",
                    missing);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte octet : digest.digest(bytes)) hex.append(String.format("%02x", octet));
        return hex.toString();
    }
}

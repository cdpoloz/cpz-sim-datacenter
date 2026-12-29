package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.DatasetIssue;
import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.example.SyntheticDatasetGenerator;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Importing the workbooks of a run: reading, linking, validating and selecting the metric.
 *
 * <p>Every fixture is produced by this test, either as a workbook generated into a temporary
 * directory from the project's own template or as observations built in memory. Nothing is read
 * from outside the repository.
 *
 * @author CPZ
 */
class SiteDatasetImporterTest {

    @TempDir
    static Path temporary;

    private static final Path PILOT_CONFIGURATION = Path.of("data/config/synthetic-dataset-pilot.json");
    private static final Path TEMPLATE = Path.of("docs/templates/datacenter-customer-dataset-template.xlsx");
    private static final RoomCode SYN_ROOM = new RoomCode("SYN-ROOM");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final Duration HOLD = Duration.ofSeconds(3);

    private static Path pilotWorkbook;
    private static DatacenterDefinition pilotDefinition;
    private static Datacenter pilotModel;

    private final SiteDatasetImporter importer = new SiteDatasetImporter();

    @BeforeAll
    static void generate() throws Exception {
        pilotWorkbook = temporary.resolve("pilot.xlsx");
        SyntheticDatasetGenerator.generate(TEMPLATE, pilotWorkbook);
        pilotDefinition = new JsonDatacenterConfigLoader().load(PILOT_CONFIGURATION);
        pilotModel = new DatacenterFactory().create(pilotDefinition);
    }

    // Fixtures

    private static RoomDatasetBinding pilotLink() {
        return new RoomDatasetBinding("synthetic-20-rack-pilot", "synthetic-dataset-pilot", "1",
                "synthetic-three-instants");
    }

    private static ReplayRoomSource replay(Path workbook, RoomDatasetBinding link,
            DatacenterDataInputMode mode) {
        return new ReplayRoomSource(mode, workbook, link, HOLD);
    }

    /** A two-slot room; both rooms of the fixtures repeat the same local codes on purpose. */
    private static DatacenterDefinition room(String code, String... offlineSlots) {
        List<ServerDefinition> servers = new ArrayList<>();
        for (String slot : List.of("S01", "S02")) {
            boolean offline = List.of(offlineSlots).contains(slot);
            servers.add(new ServerDefinition("C01", "R01", slot, "MODEL",
                    offline ? HardwareStatus.OFFLINE.name() : "OK", ServerRole.GENERAL_PURPOSE, 1.0f));
        }
        return new DatacenterDefinition("Room " + code,
                new DatacenterLayoutDefinition(new RoomDefinition(code, "Name " + code),
                        List.of(new RackDefinition("R01", "C01", "R01", List.of("S01", "S02")))),
                List.of(new ServerModelDefinition("MODEL", "CPZ", "Model", 100.0f, 300.0f)),
                servers, null);
    }

    private static Datacenter model(DatacenterDefinition definition) {
        return new DatacenterFactory().create(definition);
    }

    private static Map<String, Object> metadata(String roomCode, String datasetId) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("schemaVersion", "0.1-proposed");
        values.put("datasetId", datasetId);
        values.put("partId", "P01");
        values.put("configurationId", "CPZ-MS08");
        values.put("configurationVersion", "v1");
        values.put("roomCode", roomCode);
        values.put("sourceName", "SiteDatasetImporterTest");
        values.put("sourceTimezone", "UTC");
        values.put("normalizedAtUtc", START.toString());
        values.put("nominalSamplingIntervalSeconds", 3.0);
        values.put("coverageStartUtc", START.toString());
        values.put("coverageEndExclusiveUtc", COVERAGE_END.toString());
        values.put("sourceManifest", "generated by the test; never customer data");
        values.put("normalizationNotes", "synthetic");
        return values;
    }

    private static Map<String, Object> sample(String roomCode, String slot, int second,
            double utilization) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("timestampUtc", START.plusSeconds(second).toString());
        values.put("roomCode", roomCode);
        values.put("column", "C01");
        values.put("rackCode", "R01");
        values.put("slot", slot);
        values.put("utilizationFraction", utilization);
        values.put("electricalPowerWatts", 100.0 + 200.0 * utilization);
        values.put("sampleKind", "INSTANTANEOUS");
        values.put("quality", "VALID");
        values.put("provenance", "ASSUMED");
        return values;
    }

    /** A clean two-server, four-sample dataset for one room. */
    private static CustomerDataset dataset(String roomCode, String datasetId) {
        return dataset(roomCode, datasetId, rows -> { });
    }

    private static CustomerDataset dataset(String roomCode, String datasetId,
            java.util.function.Consumer<List<Map<String, Object>>> edit) {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (String slot : List.of("S01", "S02"))
            for (int second : List.of(0, 3, 6, 9))
                raw.add(sample(roomCode, slot, second, 0.20 + second / 100.0));
        edit.accept(raw);
        List<DatasetRow> rows = new ArrayList<>();
        for (int index = 0; index < raw.size(); index++)
            rows.add(new DatasetRow("ServerSamples", index + 7, raw.get(index)));
        Map<String, List<DatasetRow>> sheets = new LinkedHashMap<>();
        sheets.put("EntityMapping", List.of());
        sheets.put("ServerSamples", rows);
        sheets.put("RackSamples", List.of());
        sheets.put("RoomSamples", List.of());
        sheets.put("CoolingSamples", List.of());
        return new CustomerDataset(metadata(roomCode, datasetId), sheets);
    }

    private static RoomDatasetBinding link(String datasetId) {
        return new RoomDatasetBinding(datasetId, "CPZ-MS08", "v1", "P01");
    }

    private SiteDatasetImporter.RoomAttempt examine(RoomCode room, CustomerDataset dataset,
            RoomDatasetBinding declared, DatacenterDataInputMode mode) {
        DatacenterDefinition definition = room(room.value());
        return importer.examine(room, replay(Path.of(room.value() + ".xlsx"), declared, mode),
                definition, model(definition), dataset, "0".repeat(64));
    }

    private static List<String> messages(SiteDatasetImporter.RoomAttempt attempt) {
        return attempt.diagnostics().stream().map(SiteDatasetImportIssue::message).toList();
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder(64);
        for (byte octet : MessageDigest.getInstance("SHA-256").digest(bytes))
            hex.append(String.format("%02x", octet));
        return hex.toString();
    }

    // Reading

    @Test
    void aRealWorkbookIsImportedWithTheDigestOfTheBytesThatWereParsed() throws Exception {
        byte[] before = Files.readAllBytes(pilotWorkbook);
        SiteDatasetImporter.RoomAttempt attempt = importer.importRoom(SYN_ROOM,
                replay(pilotWorkbook, pilotLink(), DatacenterDataInputMode.UTILIZATION_DRIVEN),
                pilotDefinition, pilotModel);

        assertEquals(List.of(), attempt.diagnostics());
        RoomDatasetImport imported = attempt.imported().orElseThrow();
        assertEquals(sha256(before), imported.sha256());
        assertEquals(SYN_ROOM, imported.room());
        assertEquals(pilotWorkbook, imported.workbook());
        assertEquals(600, imported.serverSampleCount());
        assertEquals("utilizationFraction", imported.authoritativeMetric());
        assertEquals(SyntheticDatasetGenerator.START, imported.datasetOrigin());
        assertEquals("synthetic-20-rack-pilot", imported.datasetIdInWorkbook().orElseThrow());
        assertEquals(HOLD, imported.maximumHold());
        // Importing is read-only, digest included.
        assertArrayEquals(before, Files.readAllBytes(pilotWorkbook));
    }

    @Test
    void powerModeSelectsTheOtherMetricOverTheSameObservations() {
        SiteDatasetImporter.RoomAttempt attempt = importer.importRoom(SYN_ROOM,
                replay(pilotWorkbook, pilotLink(), DatacenterDataInputMode.POWER_DRIVEN),
                pilotDefinition, pilotModel);
        assertEquals("electricalPowerWatts", attempt.imported().orElseThrow().authoritativeMetric());
    }

    @Test
    void anAbsentWorkbookIsAReadFailureAndNothingElse() {
        SiteDatasetImporter.RoomAttempt attempt = importer.importRoom(SYN_ROOM,
                replay(temporary.resolve("absent.xlsx"), pilotLink(),
                        DatacenterDataInputMode.UTILIZATION_DRIVEN),
                pilotDefinition, pilotModel);
        assertTrue(attempt.imported().isEmpty());
        assertEquals(1, attempt.diagnostics().size());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.READ, issue.phase());
        assertTrue(issue.causeType().isPresent());
        assertTrue(issue.describe().contains("absent.xlsx"), issue.describe());
    }

    @Test
    void anUnparsableWorkbookFailsToReadAndLeavesTheFileIntact() throws Exception {
        Path broken = temporary.resolve("broken.xlsx");
        Files.write(broken, "this is not a spreadsheet".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(broken);

        SiteDatasetImporter.RoomAttempt attempt = importer.importRoom(SYN_ROOM,
                replay(broken, pilotLink(), DatacenterDataInputMode.UTILIZATION_DRIVEN),
                pilotDefinition, pilotModel);

        assertTrue(attempt.imported().isEmpty());
        assertEquals(SiteDatasetImportPhase.READ, attempt.diagnostics().getFirst().phase());
        assertArrayEquals(before, Files.readAllBytes(broken));
        // Everything the failed read opened is closed: the file can be replaced and removed.
        Files.write(broken, before);
        Files.delete(broken);
        assertFalse(Files.exists(broken));
    }

    // The declared link

    @Test
    void aWorkbookThatIsNotTheOneTheRunDeclaredIsRefusedOnItsIdentity() {
        SiteDatasetImporter.RoomAttempt attempt =
                examine(ROOM_01, dataset("ROOM-01", "MS08-ROOM-01"), link("MS08-ROOM-99"),
                        DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.LINK, issue.phase());
        assertEquals("datasetId", issue.field().orElseThrow());
        assertTrue(issue.message().contains("declared datasetId 'MS08-ROOM-99'"), issue.message());
        assertTrue(issue.message().contains("'MS08-ROOM-01'"), issue.message());
    }

    @Test
    void swappedWorkbooksAreRefusedForBothRooms() {
        // Each room is handed the other's observations. The declared identity catches it, and so
        // does the room code the dataset carries.
        for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
            String otherRoom = room.equals(ROOM_01) ? "ROOM-02" : "ROOM-01";
            SiteDatasetImporter.RoomAttempt attempt = examine(room,
                    dataset(otherRoom, "MS08-" + otherRoom), link("MS08-" + room.value()),
                    DatacenterDataInputMode.UTILIZATION_DRIVEN);
            assertTrue(attempt.imported().isEmpty(), room.value());
            assertTrue(attempt.diagnostics().stream()
                    .anyMatch(issue -> issue.phase() == SiteDatasetImportPhase.LINK
                            && "datasetId".equals(issue.field().orElse(""))), room.value());
            assertTrue(attempt.diagnostics().stream()
                    .anyMatch(issue -> issue.phase() == SiteDatasetImportPhase.VALIDATION
                            && "roomCode".equals(issue.field().orElse(""))), room.value());
        }
    }

    @Test
    void aDeclaredPartIsCheckedAndAnUndeclaredOneIsNot() {
        CustomerDataset dataset = dataset("ROOM-01", "MS08-ROOM-01");
        assertTrue(examine(ROOM_01, dataset, new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1",
                "P99"), DatacenterDataInputMode.UTILIZATION_DRIVEN).diagnostics().stream()
                .anyMatch(issue -> "partId".equals(issue.field().orElse(""))));
        assertTrue(examine(ROOM_01, dataset, new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"),
                DatacenterDataInputMode.UTILIZATION_DRIVEN).imported().isPresent());
    }

    @Test
    void theExchangeVersionIsCheckedByTheRuleThatAlreadyOwnsIt() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01, dataset("ROOM-01", "MS08-ROOM-01"),
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v2"),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        assertEquals(1, attempt.diagnostics().size());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.VALIDATION, issue.phase());
        assertEquals("configurationVersion", issue.field().orElseThrow());
    }

    @Test
    void anUnsupportedSchemaVersionIsRefused() {
        Map<String, Object> metadata = metadata("ROOM-01", "MS08-ROOM-01");
        metadata.put("schemaVersion", "0.2-proposed");
        CustomerDataset wrong = new CustomerDataset(metadata,
                dataset("ROOM-01", "MS08-ROOM-01").sheets());
        assertTrue(examine(ROOM_01, wrong, link("MS08-ROOM-01"),
                DatacenterDataInputMode.UTILIZATION_DRIVEN).diagnostics().stream()
                .anyMatch(issue -> "schemaVersion".equals(issue.field().orElse(""))));
    }

    // Content rules

    @Test
    void cleanObservationsWithAssumedProvenanceAreAccepted() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01, dataset("ROOM-01", "MS08-ROOM-01"),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertEquals(List.of(), attempt.diagnostics());
        assertEquals(8, attempt.imported().orElseThrow().serverSampleCount());
    }

    @Test
    void twoRoomsMayRepeatEveryLocalCode() {
        for (RoomCode room : List.of(ROOM_01, ROOM_02))
            assertTrue(examine(room, dataset(room.value(), "MS08-" + room.value()),
                    link("MS08-" + room.value()), DatacenterDataInputMode.UTILIZATION_DRIVEN)
                    .imported().isPresent(), room.value());
    }

    @Test
    void aDuplicatedEntityAndInstantIsRefused() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> rows.add(sample("ROOM-01", "S01", 3, 0.5))),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(messages(attempt).contains("Duplicate entity/timestamp key"), messages(attempt).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPECT", "INVALID", "UNASSESSED"})
    void anObservationThatIsNotApprovedStopsTheRun(String quality) {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> rows.getFirst().put("quality", quality)),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(DatasetIssue.Severity.WARNING, issue.severity());
        assertEquals("quality", issue.field().orElseThrow());
    }

    @Test
    void anUnresolvedProvenanceStopsTheRun() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01",
                        rows -> rows.getFirst().put("provenance", "UNSPECIFIED")),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        assertTrue(attempt.diagnostics().stream()
                .anyMatch(issue -> "provenance".equals(issue.field().orElse(""))));
    }

    @Test
    void intervalMeansAreNotInstantaneousObservations() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> {
                    rows.getFirst().put("sampleKind", "INTERVAL_MEAN");
                    rows.getFirst().put("intervalSeconds", 3.0);
                }),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        // The dataset rules accept the interval; the bounded server selection does not.
        assertEquals(SiteDatasetImportPhase.VALIDATION, attempt.diagnostics().getFirst().phase());
        assertTrue(attempt.diagnostics().getFirst().causeMessage().orElseThrow()
                .contains("INSTANTANEOUS"), attempt.diagnostics().getFirst().describe());
    }

    @Test
    void powerBeyondTheInstalledMaximumIsNotClamped() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01",
                        rows -> rows.getFirst().put("electricalPowerWatts", 301.0)),
                link("MS08-ROOM-01"), DatacenterDataInputMode.POWER_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        assertTrue(messages(attempt).stream()
                .anyMatch(message -> message.contains("Exceeds configured maximum")),
                messages(attempt).toString());
    }

    @Test
    void anObservedIdentityTheRoomDoesNotInstallIsRefused() {
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> rows.getFirst().put("slot", "S99")),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(messages(attempt).contains("Unknown installed server"), messages(attempt).toString());
    }

    @Test
    void aSampleIdentityThatContradictsTheCrosswalkIsRefused() {
        CustomerDataset clean = dataset("ROOM-01", "MS08-ROOM-01");
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("entityType", "SERVER");
        mapping.put("sourceEntityId", "server-1");
        mapping.put("roomCode", "ROOM-01");
        mapping.put("column", "C01");
        mapping.put("rackCode", "R01");
        mapping.put("slot", "S02");
        Map<String, List<DatasetRow>> sheets = new LinkedHashMap<>(clean.sheets());
        sheets.put("EntityMapping", List.of(new DatasetRow("EntityMapping", 7, mapping)));
        List<DatasetRow> rows = new ArrayList<>();
        for (DatasetRow row : clean.rows("ServerSamples")) {
            Map<String, Object> values = new LinkedHashMap<>(row.values());
            if ("S01".equals(values.get("slot"))) values.put("sourceEntityId", "server-1");
            rows.add(new DatasetRow(row.sheet(), row.excelRow(), values));
        }
        sheets.put("ServerSamples", rows);

        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                new CustomerDataset(clean.metadata(), sheets), link("MS08-ROOM-01"),
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        assertTrue(messages(attempt).contains("Sample identity conflicts with EntityMapping"),
                messages(attempt).toString());
    }

    @Test
    void anInstalledOfflineServerStillNeedsItsSeries() {
        DatacenterDefinition definition = room("ROOM-01", "S02");
        CustomerDataset withoutOffline = dataset("ROOM-01", "MS08-ROOM-01",
                rows -> rows.removeIf(values -> "S02".equals(values.get("slot"))));
        SiteDatasetImporter.RoomAttempt attempt = importer.examine(ROOM_01,
                replay(Path.of("ROOM-01.xlsx"), link("MS08-ROOM-01"),
                        DatacenterDataInputMode.UTILIZATION_DRIVEN),
                definition, model(definition), withoutOffline, "0".repeat(64));
        assertTrue(attempt.imported().isEmpty());
        assertTrue(attempt.diagnostics().getFirst().causeMessage().orElseThrow()
                .contains("No dataset series for installed server"),
                attempt.diagnostics().getFirst().describe());
    }

    // The authoritative metric

    @Test
    void aMissingMetricIsRefusedEvenOnARowOutsideTheRunWindow() {
        // The last sample, at nine seconds, is outside a window the run need not even ask for.
        SiteDatasetImporter.RoomAttempt attempt = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01",
                        rows -> rows.getLast().remove("electricalPowerWatts")),
                link("MS08-ROOM-01"), DatacenterDataInputMode.POWER_DRIVEN);
        assertTrue(attempt.imported().isEmpty());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.METRIC, issue.phase());
        assertEquals("electricalPowerWatts", issue.field().orElseThrow());
        assertEquals(14, issue.excelRow().orElseThrow());
        // The same observations are complete for the other mode.
        assertTrue(examine(ROOM_01, dataset("ROOM-01", "MS08-ROOM-01",
                        rows -> rows.getLast().remove("electricalPowerWatts")),
                link("MS08-ROOM-01"), DatacenterDataInputMode.UTILIZATION_DRIVEN)
                .imported().isPresent());
    }

    @Test
    void theOptionalMetricAndItsObservationsAreKeptWhole() {
        RoomDatasetImport imported = examine(ROOM_01, dataset("ROOM-01", "MS08-ROOM-01"),
                link("MS08-ROOM-01"), DatacenterDataInputMode.POWER_DRIVEN).imported().orElseThrow();
        DatasetRow first = imported.dataset().rows("ServerSamples").getFirst();
        assertEquals(0.20, first.number("utilizationFraction"));
        assertEquals(140.0, first.number("electricalPowerWatts"));
        assertEquals("ASSUMED", first.text("provenance"));
        assertEquals("P01", imported.dataset().metadata().get("partId"));
    }

    // Independence and order

    @Test
    void everyProblemIsReportedAndTheOrderIsStable() {
        SiteDatasetImporter.RoomAttempt first = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> {
                    rows.get(0).put("quality", "SUSPECT");
                    rows.get(1).put("provenance", "UNSPECIFIED");
                    rows.get(2).put("slot", "S99");
                }),
                link("MS08-ROOM-91"), DatacenterDataInputMode.UTILIZATION_DRIVEN);
        SiteDatasetImporter.RoomAttempt second = examine(ROOM_01,
                dataset("ROOM-01", "MS08-ROOM-01", rows -> {
                    rows.get(0).put("quality", "SUSPECT");
                    rows.get(1).put("provenance", "UNSPECIFIED");
                    rows.get(2).put("slot", "S99");
                }),
                link("MS08-ROOM-91"), DatacenterDataInputMode.UTILIZATION_DRIVEN);

        assertEquals(first.diagnostics(), second.diagnostics());
        assertTrue(first.diagnostics().size() >= 4, first.diagnostics().toString());
        // The link comes first, then the rows in source order.
        assertEquals(SiteDatasetImportPhase.LINK, first.diagnostics().getFirst().phase());
        List<Integer> rows = first.diagnostics().stream()
                .filter(issue -> issue.phase() == SiteDatasetImportPhase.VALIDATION)
                .map(issue -> issue.excelRow().orElse(0)).toList();
        assertEquals(rows.stream().sorted().toList(), rows, rows.toString());
    }

    @Test
    void aDiagnosticNamesItsRoomAndItsWorkbook() {
        SiteDatasetImportIssue issue = examine(ROOM_02, dataset("ROOM-02", "MS08-ROOM-02"),
                link("wrong"), DatacenterDataInputMode.UTILIZATION_DRIVEN).diagnostics().getFirst();
        assertEquals(ROOM_02, issue.room());
        assertEquals(Path.of("ROOM-02.xlsx"), issue.workbook());
        assertTrue(issue.describe().contains("room 'ROOM-02'"), issue.describe());
        assertTrue(issue.describe().contains("ROOM-02.xlsx"), issue.describe());
    }

    // A whole site

    @Test
    void aSiteIsImportedWholeOrNotAtAll() throws Exception {
        Path second = temporary.resolve("second.xlsx");
        if (!Files.exists(second)) Files.copy(pilotWorkbook, second);
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(pilotDefinition)));
        Map<RoomCode, Datacenter> models = Map.of(SYN_ROOM, pilotModel);

        SiteDatasetPlan good = SiteDatasetPlan.of(SyntheticDatasetGenerator.START, 2,
                Duration.ofMinutes(15), List.of(new SiteDatasetPlan.RoomEntry(SYN_ROOM,
                        replay(pilotWorkbook, pilotLink(), DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        SiteDatasetImport imported = importer.importAll(good, site, models);
        assertEquals(1, imported.importedRoomCount());
        assertSame(good, imported.plan());
        assertTrue(imported.of(SYN_ROOM).isPresent());

        SiteDatasetPlan bad = SiteDatasetPlan.of(SyntheticDatasetGenerator.START, 2,
                Duration.ofMinutes(15), List.of(new SiteDatasetPlan.RoomEntry(SYN_ROOM,
                        replay(pilotWorkbook, new RoomDatasetBinding("other", "synthetic-dataset-pilot", "1"),
                                DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        SiteDatasetImportException refused =
                assertThrows(SiteDatasetImportException.class, () -> importer.importAll(bad, site, models));
        assertEquals(1, refused.diagnostics().size());
        assertEquals(SiteDatasetImportPhase.LINK, refused.diagnostics().getFirst().phase());
        assertTrue(refused.getMessage().contains("the datasets of this run were refused"),
                refused.getMessage());
    }

    @Test
    void aSyntheticRoomImportsNothing() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(pilotDefinition)));
        SiteDatasetPlan plan = SiteDatasetPlan.of(SyntheticDatasetGenerator.START, 2,
                Duration.ofMinutes(15), List.of(new SiteDatasetPlan.RoomEntry(SYN_ROOM,
                        new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        SiteDatasetImport imported = importer.importAll(plan, site, Map.of(SYN_ROOM, pilotModel));
        assertEquals(0, imported.importedRoomCount());
        assertTrue(imported.of(SYN_ROOM).isEmpty());
    }

    @Test
    void aReplayedRoomWithoutAModelIsARefusedArgument() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(pilotDefinition)));
        SiteDatasetPlan plan = SiteDatasetPlan.of(SyntheticDatasetGenerator.START, 2,
                Duration.ofMinutes(15), List.of(new SiteDatasetPlan.RoomEntry(SYN_ROOM,
                        replay(pilotWorkbook, pilotLink(), DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        assertThrows(IllegalArgumentException.class, () -> importer.importAll(plan, site, Map.of()));
    }
}

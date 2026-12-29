package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.COVERAGE_END;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.OFFSETS;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.START;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.STEP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The identity a run records for a dataset is the one the workbook carried, not the one the run
 * expected — and where the run did state a value, nothing that disagrees with it gets that far.
 *
 * @author CPZ
 */
class SiteDatasetIdentityTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final Duration PERIOD = Duration.ofSeconds(2);
    private static final Duration HOLD = Duration.ofSeconds(3);
    private static final long SEED = 1234L;

    private DatacenterDefinition room;
    private DatacenterSiteDefinition declaredSite;
    private Path workbook;

    @BeforeEach
    void writeTheWorkbook() throws IOException {
        room = SiteDatasetFixtures.compositionRoom("ROOM-01",
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        declaredSite = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(room)));
        workbook = write(values -> { }, "room-01.xlsx");
    }

    /** The fixture workbook declares partId P01; the edit can change its metadata. */
    private Path write(Consumer<Map<String, Object>> metadata, String name) throws IOException {
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(room, "MS08-ROOM-01", 20,
                OFFSETS, START, COVERAGE_END, rows -> { });
        Map<String, Object> edited = new java.util.LinkedHashMap<>(dataset.metadata());
        metadata.accept(edited);
        return SiteDatasetFixtures.writeWorkbook(
                new CustomerDataset(edited, dataset.sheets()), temporary.resolve(name));
    }

    private SiteDatasetPlan planWith(RoomDatasetBinding binding) {
        return SiteDatasetPlan.of(START, 4, STEP, List.of(new SiteDatasetPlan.RoomEntry(ROOM_01,
                new ReplayRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN, workbook,
                        binding, HOLD))));
    }

    /** Runs three ticks and returns what the archive recorded about the dataset. */
    private SiteRunConfiguration.RunDataset archivedIdentity(RoomDatasetBinding binding,
            String label) {
        Path root = temporary.resolve("archive-" + label);
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declaredSite, STEP,
                RoomSeedPolicy.of(SEED), planWith(binding), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, PERIOD), SitePublicationObserver.NONE,
                SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();
        }
        return new SiteArchiveReader(root).readRunConfiguration(runId)
                .replayed().orElseThrow().rooms().getFirst();
    }

    private static String sha256(Path path) throws IOException {
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte octet : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
                hex.append(String.format("%02x", octet));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // The part the run did not state

    @Test
    void aRunThatStatesNoPartStillRecordsTheOneTheWorkbookCarries() throws IOException {
        SiteRunConfiguration.RunDataset recorded = archivedIdentity(
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"), "nopart");

        assertEquals("P01", recorded.declaredPart().orElseThrow(),
                "the part comes back from disk even though the run never stated it");
        assertEquals("ROOM-01", recorded.roomCode());
        assertEquals("MS08-ROOM-01", recorded.datasetId());
        assertEquals("CPZ-MS08", recorded.configurationId());
        assertEquals("v1", recorded.configurationVersion());
        assertEquals("UTILIZATION_DRIVEN", recorded.mode());
        assertEquals(HOLD, recorded.maximumHold());
        assertEquals(sha256(workbook), recorded.sha256());
    }

    @Test
    void aRunThatStatesTheRightPartRecordsTheSameThing() throws IOException {
        SiteRunConfiguration.RunDataset stated = archivedIdentity(
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1", "P01"), "p01");
        SiteRunConfiguration.RunDataset unstated = archivedIdentity(
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"), "p01-again");

        assertEquals("P01", stated.declaredPart().orElseThrow());
        assertEquals(stated.declaredPart(), unstated.declaredPart());
        assertEquals(stated.datasetId(), unstated.datasetId());
        assertEquals(stated.configurationId(), unstated.configurationId());
        assertEquals(stated.configurationVersion(), unstated.configurationVersion());
        assertEquals(stated.sha256(), unstated.sha256());
        assertEquals(sha256(workbook), stated.sha256());
    }

    @Test
    void aRunThatStatesTheWrongPartNeverAdvances() {
        SiteDatasetImportException refused = assertThrows(SiteDatasetImportException.class,
                () -> new DatacenterSiteCoordinator(declaredSite, STEP, RoomSeedPolicy.of(SEED),
                        planWith(new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1", "P02"))));

        SiteDatasetImportIssue issue = refused.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.LINK, issue.phase());
        assertEquals("partId", issue.field().orElseThrow());
        assertTrue(issue.message().contains("'P02'"), issue.message());
        assertTrue(issue.message().contains("'P01'"), issue.message());
    }

    // The fields the run does state are still checked

    @Test
    void everyStatedFieldThatDisagreesStopsTheRunBeforeItStarts() {
        for (RoomDatasetBinding wrong : List.of(
                new RoomDatasetBinding("OTHER-DATASET", "CPZ-MS08", "v1", "P01"),
                new RoomDatasetBinding("MS08-ROOM-01", "OTHER-EXCHANGE", "v1", "P01"),
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v2", "P01")))
            assertThrows(SiteDatasetImportException.class,
                    () -> new DatacenterSiteCoordinator(declaredSite, STEP,
                            RoomSeedPolicy.of(SEED), planWith(wrong)));
    }

    @Test
    void aWorkbookOfAnotherRoomIsStillRefused() throws IOException {
        workbook = write(metadata -> metadata.put("roomCode", "ROOM-99"), "other-room.xlsx");
        SiteDatasetImportException refused = assertThrows(SiteDatasetImportException.class,
                () -> new DatacenterSiteCoordinator(declaredSite, STEP, RoomSeedPolicy.of(SEED),
                        planWith(new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"))));
        assertTrue(refused.diagnostics().stream()
                .anyMatch(issue -> "roomCode".equals(issue.field().orElse(""))),
                refused.getMessage());
    }

    @Test
    void aWorkbookWithoutItsMandatoryMetadataIsStillRefused() throws IOException {
        workbook = write(metadata -> metadata.remove("partId"), "no-part.xlsx");
        SiteDatasetImportException refused = assertThrows(SiteDatasetImportException.class,
                () -> new DatacenterSiteCoordinator(declaredSite, STEP, RoomSeedPolicy.of(SEED),
                        planWith(new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"))));
        assertTrue(refused.diagnostics().stream()
                .anyMatch(issue -> "partId".equals(issue.field().orElse(""))
                        && issue.phase() == SiteDatasetImportPhase.VALIDATION),
                refused.getMessage());
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.cpz.sim.datacenter.factory.SiteDatasetFixtures.START;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The digest of an imported workbook describes the observations that were parsed, and nothing
 * that happens to the file afterwards can make it describe something else.
 *
 * <p>The scenario is the one no comparison between two readings can survive: a file that holds A,
 * becomes B while the import is working, and is put back to A before anyone could look again. Two
 * valid workbooks of the same identity differing in one cell, {@code ServerSamples!H7}, make the
 * substitution visible: 150 W in one and 151 W in the other. The swap is driven by
 * {@link SiteDatasetReadObserver}, which fires exactly between the capture and the parse, so the
 * test is deterministic and waits for nothing.
 *
 * @author CPZ
 */
class SiteDatasetCaptureTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final Duration HOLD = Duration.ofSeconds(3);
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final String TEMPORARY_PREFIX = "cpz-sim-datacenter-dataset-";

    private DatacenterDefinition definition;
    private Datacenter model;
    private Path workbook;
    private byte[] bytesOf150;
    private byte[] bytesOf151;

    @BeforeEach
    void writeBothWorkbooks() throws IOException {
        definition = SiteDatasetFixtures.compositionRoom("ROOM-01",
                DatacenterDataInputMode.POWER_DRIVEN);
        model = new DatacenterFactory().create(definition);
        // The generating rule gives the first server's first sample 100 + 200 * (0.20 + 0.05).
        bytesOf150 = Files.readAllBytes(write(150.0, "a.xlsx"));
        bytesOf151 = Files.readAllBytes(write(151.0, "b.xlsx"));
        workbook = temporary.resolve("room-01.xlsx");
        Files.write(workbook, bytesOf150);
    }

    /** The same observations with one cell changed, written to a real workbook. */
    private Path write(double firstPowerWatts, String name) throws IOException {
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS08-ROOM-01", 20,
                SiteDatasetRunScenario.OFFSETS, START, COVERAGE_END,
                rows -> rows.getFirst().put("electricalPowerWatts", firstPowerWatts));
        return SiteDatasetFixtures.writeWorkbook(dataset, temporary.resolve(name));
    }

    private ReplayRoomSource source() {
        return new ReplayRoomSource(DatacenterDataInputMode.POWER_DRIVEN, workbook,
                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1", "P01"), HOLD);
    }

    private static double firstPowerOf(RoomDatasetImport imported) {
        return imported.dataset().rows("ServerSamples").getFirst().number("electricalPowerWatts");
    }

    private static String sha256(byte[] bytes) {
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte octet : MessageDigest.getInstance("SHA-256").digest(bytes))
                hex.append(String.format("%02x", octet));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Replaces the file with other bytes the instant the capture is taken, and records what it saw. */
    private static final class SwapAtCapture implements SiteDatasetReadObserver {

        private final byte[] replacement;
        private String digestOnDiskAfterTheSwap;
        private int captures;

        SwapAtCapture(byte[] replacement) {
            this.replacement = replacement;
        }

        @Override
        public void afterCapture(RoomCode room, Path workbook) {
            captures++;
            try {
                Files.write(workbook, replacement);
                digestOnDiskAfterTheSwap = sha256(Files.readAllBytes(workbook));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private static long temporaryCopiesInFlight() throws IOException {
        Path directory = Path.of(System.getProperty("java.io.tmpdir"));
        try (DirectoryStream<Path> entries =
                     Files.newDirectoryStream(directory, TEMPORARY_PREFIX + "*")) {
            long count = 0;
            for (Path ignored : entries) count++;
            return count;
        }
    }

    // The capture

    @Test
    void theDigestIsTheDigestOfTheObservationsThatWereParsed() {
        SiteDatasetImporter.RoomAttempt attempt = new SiteDatasetImporter()
                .importRoom(ROOM_01, source(), definition, model);
        RoomDatasetImport imported = attempt.imported().orElseThrow();

        assertEquals(List.of(), attempt.diagnostics());
        assertEquals(sha256(bytesOf150), imported.sha256());
        assertEquals(150.0, firstPowerOf(imported), 1e-9);
        assertNotEquals(sha256(bytesOf150), sha256(bytesOf151), "the two workbooks must differ");
    }

    @Test
    void aFileThatBecomesSomethingElseAndIsPutBackCannotLendItsDigestToOtherObservations()
            throws IOException {
        byte[] before = Files.readAllBytes(workbook);
        assertArrayEquals(bytesOf150, before);

        SwapAtCapture hostile = new SwapAtCapture(bytesOf151);
        RoomDatasetImport imported = new SiteDatasetImporter(hostile)
                .importRoom(ROOM_01, source(), definition, model).imported().orElseThrow();

        // Put the original back, which is what makes the substitution invisible to any check that
        // compares the file before with the file after.
        Files.write(workbook, before);
        byte[] after = Files.readAllBytes(workbook);

        assertEquals(1, hostile.captures);
        // During the whole window in which an implementation that parsed the path would have read
        // it, the file held the other workbook...
        assertEquals(sha256(bytesOf151), hostile.digestOnDiskAfterTheSwap);
        // ...and comparing the file before and after shows nothing at all, so a guard built on
        // that comparison would have accepted the result.
        assertArrayEquals(before, after);
        // The import is unaffected: the observations and the digest are both the captured ones.
        assertEquals(150.0, firstPowerOf(imported), 1e-9);
        assertEquals(sha256(bytesOf150), imported.sha256());
        assertNotEquals(sha256(bytesOf151), imported.sha256(),
                "the digest of the capture is never the digest of what replaced it");
    }

    @Test
    void theSameHoldsWhenTheSwapGoesTheOtherWay() throws IOException {
        Files.write(workbook, bytesOf151);
        SwapAtCapture hostile = new SwapAtCapture(bytesOf150);
        RoomDatasetImport imported = new SiteDatasetImporter(hostile)
                .importRoom(ROOM_01, source(), definition, model).imported().orElseThrow();

        assertEquals(151.0, firstPowerOf(imported), 1e-9);
        assertEquals(sha256(bytesOf151), imported.sha256());
        assertEquals(sha256(bytesOf150), hostile.digestOnDiskAfterTheSwap);
    }

    @Test
    void everyImportOfTheSameBytesAgreesWithAnIndependentDigest() throws IOException {
        List<String> digests = new ArrayList<>();
        List<Double> powers = new ArrayList<>();
        for (int attempt = 0; attempt < 3; attempt++) {
            // Each round starts from the same file, and each round has it swapped underneath.
            Files.write(workbook, bytesOf150);
            RoomDatasetImport imported = new SiteDatasetImporter(new SwapAtCapture(bytesOf151))
                    .importRoom(ROOM_01, source(), definition, model).imported().orElseThrow();
            digests.add(imported.sha256());
            powers.add(firstPowerOf(imported));
        }
        assertEquals(List.of(sha256(bytesOf150), sha256(bytesOf150), sha256(bytesOf150)), digests);
        assertEquals(List.of(150.0, 150.0, 150.0), powers);
    }

    // Failures and cleanup

    @Test
    void anAbsentWorkbookFailsToReadUnderItsOwnLogicalPath() throws IOException {
        Path absent = temporary.resolve("absent.xlsx");
        long before = temporaryCopiesInFlight();
        SiteDatasetImporter.RoomAttempt attempt = new SiteDatasetImporter().importRoom(ROOM_01,
                new ReplayRoomSource(DatacenterDataInputMode.POWER_DRIVEN, absent,
                        new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"), HOLD),
                definition, model);

        assertTrue(attempt.imported().isEmpty());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.READ, issue.phase());
        assertEquals(absent, issue.workbook());
        assertTrue(issue.causeType().isPresent());
        assertEquals(before, temporaryCopiesInFlight(), "a read that never started copies nothing");
    }

    @Test
    void bytesThatAreNotAWorkbookFailToReadAndLeaveNoCopyBehind() throws IOException {
        Files.write(workbook, "this is not a spreadsheet".getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(workbook);
        long copiesBefore = temporaryCopiesInFlight();

        SiteDatasetImporter.RoomAttempt attempt = new SiteDatasetImporter()
                .importRoom(ROOM_01, source(), definition, model);

        assertTrue(attempt.imported().isEmpty());
        SiteDatasetImportIssue issue = attempt.diagnostics().getFirst();
        assertEquals(SiteDatasetImportPhase.READ, issue.phase());
        assertEquals(workbook, issue.workbook(), "the diagnostic names the declared workbook");
        assertTrue(issue.causeType().isPresent());
        assertTrue(issue.describe().contains(workbook.toString()), issue.describe());
        // The original is untouched and nothing of the failed parse is left anywhere.
        assertArrayEquals(before, Files.readAllBytes(workbook));
        assertEquals(copiesBefore, temporaryCopiesInFlight(),
                "a failed parse deletes its temporary copy");
    }

    @Test
    void aSuccessfulImportLeavesNoTemporaryCopyAndDoesNotTouchTheWorkbook() throws IOException {
        byte[] before = Files.readAllBytes(workbook);
        long copiesBefore = temporaryCopiesInFlight();

        for (int attempt = 0; attempt < 3; attempt++)
            new SiteDatasetImporter().importRoom(ROOM_01, source(), definition, model)
                    .imported().orElseThrow();

        assertEquals(copiesBefore, temporaryCopiesInFlight());
        assertArrayEquals(before, Files.readAllBytes(workbook));
    }

    @Test
    void noDiagnosticAndNoImportEverNamesATemporaryPath() throws IOException {
        RoomDatasetImport imported = new SiteDatasetImporter()
                .importRoom(ROOM_01, source(), definition, model).imported().orElseThrow();
        assertEquals(workbook, imported.workbook());
        assertEquals(temporary, imported.workbook().getParent());

        Files.write(workbook, "broken".getBytes(StandardCharsets.UTF_8));
        for (SiteDatasetImportIssue issue : new SiteDatasetImporter()
                .importRoom(ROOM_01, source(), definition, model).diagnostics()) {
            assertEquals(workbook, issue.workbook());
            assertTrue(!issue.describe().contains(TEMPORARY_PREFIX), issue.describe());
            assertTrue(issue.causeMessage().map(message -> !message.contains(TEMPORARY_PREFIX))
                    .orElse(true), issue.describe());
        }
    }
}

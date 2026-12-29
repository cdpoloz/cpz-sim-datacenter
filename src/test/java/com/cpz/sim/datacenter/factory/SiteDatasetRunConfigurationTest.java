package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a replaying run writes beside its durable history, and what it refuses to write.
 *
 * @author CPZ
 */
class SiteDatasetRunConfigurationTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Duration PERIOD = Duration.ofSeconds(2);

    private List<SiteDatasetRunScenario.Room> twoRooms() throws Exception {
        return List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02",
                        DatacenterDataInputMode.POWER_DRIVEN, 55));
    }

    // What the document says

    @Test
    void theRunConfigurationNamesEveryDatasetByIdentityAndDigest() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive");
        String runId;
        SiteDatasetImport datasets;
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 4,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD))) {
            runId = site.history().identity().runId();
            datasets = site.datasets().orElseThrow();
            for (int tick = 1; tick <= 4; tick++) site.step();
            site.drainArchive();
        }

        SiteRunConfiguration configuration = new SiteArchiveReader(root).readRunConfiguration(runId);
        SiteRunConfiguration.RunReplay replay = configuration.replayed().orElseThrow();
        assertEquals(START, replay.startUtc());
        assertEquals(4, replay.points());
        assertEquals(SiteDatasetRunScenario.STEP, replay.step());
        assertEquals(2, replay.rooms().size());

        SiteRunConfiguration.RunDataset first = replay.rooms().getFirst();
        assertEquals("ROOM-01", first.roomCode());
        assertEquals("UTILIZATION_DRIVEN", first.mode());
        assertEquals("MS08-ROOM-01", first.datasetId());
        assertEquals("CPZ-MS08", first.configurationId());
        assertEquals("v1", first.configurationVersion());
        assertEquals("P01", first.declaredPart().orElseThrow());
        assertEquals(SiteDatasetRunScenario.HOLD, first.maximumHold());
        assertEquals(datasets.of(ROOM_01).orElseThrow().sha256(), first.sha256());
        assertEquals(sha256(rooms.getFirst().workbook()), first.sha256(),
                "the digest is of the bytes of the file that was imported");

        SiteRunConfiguration.RunDataset second = replay.rooms().get(1);
        assertEquals("ROOM-02", second.roomCode());
        assertEquals("POWER_DRIVEN", second.mode());
        assertNotEquals(first.sha256(), second.sha256());
    }

    @Test
    void theDocumentCarriesNoWorkbookAndNoPrivatePath() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-paths");
        String runId;
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 2,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD))) {
            runId = site.history().identity().runId();
            site.step();
            site.step();
            site.drainArchive();
        }
        String document = Files.readString(SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME), StandardCharsets.UTF_8);

        for (SiteDatasetRunScenario.Room room : rooms) {
            assertFalse(document.contains(room.workbook().toString()),
                    "the document must not carry the path a workbook was read from");
            assertFalse(document.contains(room.workbook().getFileName().toString()),
                    "nor its file name");
        }
        assertFalse(document.contains(temporary.toString()), "nor the directory it lived in");
        assertFalse(document.contains("ServerSamples"), "nor any observation");
        assertTrue(document.contains("MS08-ROOM-01"), "it does carry the declared identity");
    }

    @Test
    void aRunThatGeneratesEverythingWritesNoReplayBlock() throws Exception {
        Path root = temporary.resolve("archive-generated");
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteDatasetRunScenario.site(List.of(SiteDatasetRunScenario.generated("ROOM-01",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN))),
                SiteDatasetRunScenario.STEP, RoomSeedPolicy.of(SiteDatasetRunScenario.SEED),
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD),
                SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            site.step();
            site.step();
            site.drainArchive();
        }
        assertTrue(new SiteArchiveReader(root).readRunConfiguration(runId).replayed().isEmpty());
    }

    // Reading what an older writer produced

    @Test
    void aDocumentOfThePreviousFormatIsStillRead() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-v1");
        String runId;
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 2,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD))) {
            runId = site.history().identity().runId();
            site.step();
            site.step();
            site.drainArchive();
        }
        Path path = SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        SiteRunConfiguration current = new SiteArchiveReader(root).readRunConfiguration(runId);

        // The same run as a version 1 writer would have left it: neither a replay block nor the
        // effective modes.
        SiteRunConfiguration previous = new SiteRunConfiguration(current.runId(),
                current.siteName(), current.timeStep(), current.periodLength(),
                current.globalSeed(), current.roomSeeds(), current.siteJson(), null, null);
        String document = previous.document();
        assertTrue(document.startsWith("#" + SiteRunConfiguration.MAGIC + " "
                + SiteRunConfiguration.VERSION + " "));
        Files.writeString(path, document.replaceFirst("^(#\\S+) \\d+ ",
                "$1 " + SiteRunConfiguration.OLDEST_READABLE_VERSION + " "),
                StandardCharsets.UTF_8);

        SiteRunConfiguration read = new SiteArchiveReader(root).readRunConfiguration(runId);
        assertTrue(read.replayed().isEmpty(), "an older document simply says nothing about datasets");
        assertTrue(read.effectiveModes().isEmpty(), "nor about the modes the run used");
        assertEquals(current.runId(), read.runId());
        assertEquals(current.globalSeed(), read.globalSeed());
        assertEquals(current.roomSeeds(), read.roomSeeds());
    }

    @Test
    void aDocumentOfAnUnknownVersionIsStillRefused() {
        assertThrows(SiteArchiveException.class, () -> SiteRunConfiguration.parse(
                "#" + SiteRunConfiguration.MAGIC + " " + (SiteRunConfiguration.VERSION + 1)
                        + " 0000\n{}\n"));
        assertThrows(SiteArchiveException.class, () -> SiteRunConfiguration.parse(
                "#" + SiteRunConfiguration.MAGIC + " 0 0000\n{}\n"));
    }

    @Test
    void theDocumentVerifiesItsOwnDigestWithTheReplayBlockInIt() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-digest");
        String runId;
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 2,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD))) {
            runId = site.history().identity().runId();
            site.step();
            site.step();
            site.drainArchive();
        }
        Path path = SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        String document = Files.readString(path, StandardCharsets.UTF_8);
        Files.writeString(path, document.replace("MS08-ROOM-01", "MS08-ROOM-XX"),
                StandardCharsets.UTF_8);
        SiteArchiveException tampered = assertThrows(SiteArchiveException.class,
                () -> new SiteArchiveReader(root).readRunConfiguration(runId));
        assertTrue(tampered.getMessage().contains("digest"), tampered.getMessage());
    }

    // The archive off, and the archive broken

    @Test
    void withTheArchiveOffNothingIsWrittenAndTheRunGoesOnReplaying() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 4)) {
            assertFalse(site.archiveEnabled());
            for (int tick = 1; tick <= 4; tick++) site.step();
            assertEquals(0, site.pendingArchiveCount());
            assertEquals(0L, site.lastDurableTickIndex());
            assertTrue(site.lastArchiveFailure().isEmpty());
            assertFalse(site.retryArchive());
            assertEquals(4, site.history().fullSize());
        }
    }

    @Test
    void aDiskThatRefusesTheRunIsRetriedAndThenFinishesTheCopy() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-blocked");
        DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 4,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD));
        String runId = site.history().identity().runId();
        // A plain file where the run's directory has to go.
        Files.createDirectories(root);
        Path blocked = root.resolve(SiteArchiveLayout.encode(runId, "runId"));
        Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));

        // Three ticks of one second leave the first period behind, which is what the writer
        // tries, and fails, to put on disk.
        for (int tick = 1; tick <= 3; tick++) site.step();
        assertThrows(SiteArchiveException.class, site::drainArchive);
        assertTrue(site.lastArchiveFailure().isPresent());
        assertEquals(0L, site.lastDurableTickIndex());
        // The barrier stops the site before a single room runs again.
        assertThrows(DatacenterSiteCoordinationException.class, site::step);
        assertEquals(SiteStepFailurePhase.ARCHIVE_BARRIER, site.lastFailure().orElseThrow().phase());

        Files.delete(blocked);
        assertTrue(site.retryArchive());
        assertTrue(site.lastArchiveFailure().isEmpty());
        site.close();
        assertEquals(0, site.pendingArchiveCount(), "closing lost nothing it still owed");
        assertTrue(new SiteArchiveReader(root).hasRunConfiguration(runId));
        assertTrue(new SiteArchiveReader(root).readRunConfiguration(runId).replayed().isPresent());
    }

    @Test
    void aRestartOpensANewRunWithItsOwnConfigurationAndTheSameDatasets() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-restart");
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 4,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD))) {
            String first = site.history().identity().runId();
            // A configuration is published with the first unit, so a period has to close first.
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();

            // The workbooks are gone, and the restart reads none of them.
            for (SiteDatasetRunScenario.Room room : rooms) Files.delete(room.workbook());
            site.restart();
            String second = site.history().identity().runId();
            assertNotEquals(first, second, "a restart is a new run");
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();

            SiteArchiveReader reader = new SiteArchiveReader(root);
            assertTrue(reader.hasRunConfiguration(first));
            assertTrue(reader.hasRunConfiguration(second));
            SiteRunConfiguration before = reader.readRunConfiguration(first);
            SiteRunConfiguration after = reader.readRunConfiguration(second);
            assertEquals(before.replayed().orElseThrow().rooms(),
                    after.replayed().orElseThrow().rooms(),
                    "the same datasets drove both runs, digests included");
            assertNotEquals(before.runId(), after.runId());
        }
    }

    @Test
    void periodsFollowTheStepTimesTheTickAndTheDurablePrefixIsContiguous() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        Path root = temporary.resolve("archive-periods");
        DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6,
                SiteHistoryPolicy.defaults(), SiteArchivePolicy.under(root, PERIOD));
        String runId = site.history().identity().runId();
        try (site) {
            for (int tick = 1; tick <= 6; tick++) site.step();
            site.drainArchive();
            // A period reaches disk once a later tick has left it: two of the three are durable
            // while the run is still open, and the third is the one it is standing in.
            assertEquals(4L, site.lastDurableTickIndex());
        }
        // Six ticks of one second in periods of two seconds: three whole periods once it closes.
        assertEquals(6L, site.lastDurableTickIndex());
        SiteArchiveReader reader = new SiteArchiveReader(root);
        for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
            List<Long> periods = reader.periods(runId, room);
            assertEquals(List.of(0L, 1L, 2L), periods, room.value());
            SiteArchiveUnit unit = reader.read(runId, room, 0L);
            // The first unit covers the ticks of the first period and no others.
            assertEquals(1L, unit.firstTickIndex());
            assertEquals(2L, unit.lastTickIndex());
            assertEquals(PERIOD, unit.periodLength());
            assertEquals(SiteDatasetRunScenario.STEP, unit.timeStep());
            // A period is step times tick count, and the unit says so itself.
            assertEquals(PERIOD, unit.timeStep().multipliedBy(unit.tickCount()));
        }
    }

    private static String sha256(Path path) throws IOException {
        try {
            byte[] value = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(path));
            StringBuilder hex = new StringBuilder(64);
            for (byte octet : value) hex.append(String.format("%02x", octet));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

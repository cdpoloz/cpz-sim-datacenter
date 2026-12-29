package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.COVERAGE_END;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.OFFSETS;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.START;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.STEP;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run records the configuration it was given and, separately, what it actually ran with.
 *
 * <p>Three rooms make the distinction visible at once: one replayed under a mode its declaration
 * does not have, one generated under a substituted mode, and one left alone. A fourth site, with
 * no plan, is the control.
 *
 * @author CPZ
 */
class SiteDatasetEffectiveConfigurationTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode ROOM_03 = new RoomCode("ROOM-03");
    private static final Duration PERIOD = Duration.ofSeconds(2);
    private static final Duration HOLD = Duration.ofSeconds(3);
    private static final long SEED = 1234L;

    // Fixtures

    /** Every room declares UTILIZATION_DRIVEN; the plan is what changes some of them. */
    private static DatacenterDefinition declared(String code) {
        return SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                com.cpz.sim.datacenter.input.TemperatureInputGranularity.RACK);
    }

    private static DatacenterSiteDefinition site(List<DatacenterDefinition> rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private Path workbookFor(DatacenterDefinition room, double base) throws IOException {
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(room,
                "MS08-" + room.layout().room().code(), base, OFFSETS, START, COVERAGE_END,
                rows -> { });
        return SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(room.layout().room().code() + "-" + System.nanoTime() + ".xlsx"));
    }

    private static DatacenterSiteDefinition loadFrom(SiteRunConfiguration configuration,
            Path directory) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve("recovered-site.json");
        Files.writeString(file, configuration.siteJson(), StandardCharsets.UTF_8);
        return new JsonDatacenterConfigLoader().loadSite(file);
    }

    private static Map<String, SiteRunConfiguration.RunRoomMode> modesOf(
            SiteRunConfiguration configuration) {
        Map<String, SiteRunConfiguration.RunRoomMode> byRoom = new LinkedHashMap<>();
        for (SiteRunConfiguration.RunRoomMode mode : configuration.effectiveModes().orElseThrow())
            byRoom.put(mode.roomCode(), mode);
        return byRoom;
    }

    // The declaration and the effective modes

    @Test
    void theDeclarationIsRecordedAsGivenAndTheEffectiveModesBesideIt() throws Exception {
        DatacenterDefinition replayed = declared("ROOM-01");
        DatacenterDefinition substituted = declared("ROOM-02");
        DatacenterDefinition untouched = declared("ROOM-03");
        DatacenterSiteDefinition declaredSite =
                site(List.of(replayed, substituted, untouched));
        Path workbook = workbookFor(replayed, 20);

        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 4, STEP, List.of(
                new SiteDatasetPlan.RoomEntry(ROOM_01, new ReplayRoomSource(
                        DatacenterDataInputMode.POWER_DRIVEN, workbook,
                        new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"), HOLD)),
                new SiteDatasetPlan.RoomEntry(ROOM_02,
                        new SyntheticRoomSource(DatacenterDataInputMode.POWER_DRIVEN)),
                new SiteDatasetPlan.RoomEntry(ROOM_03,
                        new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN))));

        Path root = temporary.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declaredSite, STEP,
                RoomSeedPolicy.of(SEED), plan, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, PERIOD), SitePublicationObserver.NONE,
                SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();

            // The coordinator keeps the declaration whole, and answers the effective mode apart.
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    site.declaredSite().findRoom(ROOM_01).orElseThrow().definition().dataInputMode());
            assertEquals(DatacenterDataInputMode.POWER_DRIVEN,
                    site.effectiveMode(ROOM_01).orElseThrow());
            assertEquals(DatacenterDataInputMode.POWER_DRIVEN,
                    site.effectiveMode(ROOM_02).orElseThrow());
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    site.effectiveMode(ROOM_03).orElseThrow());
            assertTrue(site.effectiveMode(new RoomCode("ROOM-99")).isEmpty());
            // The argument itself was not modified.
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    declaredSite.findRoom(ROOM_01).orElseThrow().definition().dataInputMode());

            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();
        }

        SiteRunConfiguration configuration =
                new SiteArchiveReader(root).readRunConfiguration(runId);

        // The site block is the declaration, mode included, for every room.
        DatacenterSiteDefinition recovered = loadFrom(configuration, temporary.resolve("recovered"));
        assertEquals(3, recovered.roomCount());
        for (RoomCode room : List.of(ROOM_01, ROOM_02, ROOM_03))
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    recovered.findRoom(room).orElseThrow().definition().dataInputMode(),
                    room.value() + " is recorded as it was declared");
        assertEquals(PowerInputGranularity.SERVER,
                recovered.findRoom(ROOM_01).orElseThrow().definition().powerInputGranularity());

        // And what ran is recorded beside it, for every room, replayed or not.
        Map<String, SiteRunConfiguration.RunRoomMode> modes = modesOf(configuration);
        assertEquals(List.of("ROOM-01", "ROOM-02", "ROOM-03"), List.copyOf(modes.keySet()));
        assertEquals("UTILIZATION_DRIVEN", modes.get("ROOM-01").declaredMode());
        assertEquals("POWER_DRIVEN", modes.get("ROOM-01").effectiveMode());
        assertFalse(modes.get("ROOM-01").unchanged());
        assertEquals("POWER_DRIVEN", modes.get("ROOM-02").effectiveMode());
        assertFalse(modes.get("ROOM-02").unchanged());
        assertTrue(modes.get("ROOM-03").unchanged());
        // The replay block covers only the replayed room.
        assertEquals(1, configuration.replayed().orElseThrow().rooms().size());
        assertEquals("POWER_DRIVEN",
                configuration.replayed().orElseThrow().rooms().getFirst().mode());
    }

    @Test
    void aSiteWithNoPlanRecordsItsOwnModesUnchanged() throws Exception {
        DatacenterSiteDefinition declaredSite = site(List.of(declared("ROOM-01")));
        Path root = temporary.resolve("archive-control");
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declaredSite, STEP,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, PERIOD), SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    site.effectiveMode(ROOM_01).orElseThrow());
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();
        }
        SiteRunConfiguration configuration =
                new SiteArchiveReader(root).readRunConfiguration(runId);
        assertTrue(configuration.replayed().isEmpty());
        SiteRunConfiguration.RunRoomMode mode = modesOf(configuration).get("ROOM-01");
        assertTrue(mode.unchanged());
        assertEquals("UTILIZATION_DRIVEN", mode.effectiveMode());
    }

    @Test
    void theCompositionStaysEffectiveAcrossARestartAndTheOldRunIsStillReadable() throws Exception {
        DatacenterDefinition replayed = declared("ROOM-01");
        DatacenterSiteDefinition declaredSite = site(List.of(replayed));
        Path workbook = workbookFor(replayed, 20);
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 4, STEP, List.of(
                new SiteDatasetPlan.RoomEntry(ROOM_01, new ReplayRoomSource(
                        DatacenterDataInputMode.POWER_DRIVEN, workbook,
                        new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1"), HOLD))));

        Path root = temporary.resolve("archive-restart");
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declaredSite, STEP,
                RoomSeedPolicy.of(SEED), plan, SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, PERIOD), SitePublicationObserver.NONE,
                SiteOperationObserver.NONE)) {
            String first = site.history().identity().runId();
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();

            Files.delete(workbook);
            site.restart();
            String second = site.history().identity().runId();
            assertNotEquals(first, second);
            // The rebuilt rooms still run the effective mode, and the declaration is still whole.
            assertEquals(DatacenterDataInputMode.POWER_DRIVEN,
                    site.effectiveMode(ROOM_01).orElseThrow());
            assertEquals(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    site.declaredSite().findRoom(ROOM_01).orElseThrow().definition().dataInputMode());
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();

            SiteArchiveReader reader = new SiteArchiveReader(root);
            for (String runId : List.of(first, second)) {
                SiteRunConfiguration configuration = reader.readRunConfiguration(runId);
                assertEquals("UTILIZATION_DRIVEN", modesOf(configuration).get("ROOM-01").declaredMode());
                assertEquals("POWER_DRIVEN", modesOf(configuration).get("ROOM-01").effectiveMode());
            }
        }
    }

    @Test
    void aDocumentOfVersionTwoKeepsItsOwnMeaningAndInventsNoModes() throws Exception {
        DatacenterSiteDefinition declaredSite = site(List.of(declared("ROOM-01")));
        Path root = temporary.resolve("archive-v2");
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declaredSite, STEP,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(root, PERIOD), SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            for (int tick = 1; tick <= 3; tick++) site.step();
            site.drainArchive();
        }
        Path path = SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        SiteRunConfiguration current = new SiteArchiveReader(root).readRunConfiguration(runId);

        // What a version 2 writer left: a replay block but no separate modes.
        SiteRunConfiguration asVersionTwo = new SiteRunConfiguration(current.runId(),
                current.siteName(), current.timeStep(), current.periodLength(),
                current.globalSeed(), current.roomSeeds(), current.siteJson(),
                current.replayed().orElse(null), null);
        Files.writeString(path, asVersionTwo.document().replaceFirst("^(#\\S+) \\d+ ", "$1 2 "),
                StandardCharsets.UTF_8);

        SiteRunConfiguration read = new SiteArchiveReader(root).readRunConfiguration(runId);
        assertTrue(read.effectiveModes().isEmpty(),
                "a version 2 document records no separate modes, and none are invented");
        assertEquals(current.siteJson(), read.siteJson());
        assertEquals(current.roomSeeds(), read.roomSeeds());
    }

    // The modes a configuration holds are its own

    /** Two rooms with modes nothing else in these fixtures repeats, in an order worth losing. */
    private static List<SiteRunConfiguration.RunRoomMode> twoDistinguishableRooms() {
        List<SiteRunConfiguration.RunRoomMode> modes = new ArrayList<>();
        modes.add(new SiteRunConfiguration.RunRoomMode("ROOM-A", "UTILIZATION_DRIVEN",
                "POWER_DRIVEN"));
        modes.add(new SiteRunConfiguration.RunRoomMode("ROOM-B", "POWER_DRIVEN",
                "TEMPERATURE_DRIVEN"));
        return modes;
    }

    private static SiteRunConfiguration configurationWith(
            List<SiteRunConfiguration.RunRoomMode> modes) {
        return new SiteRunConfiguration("run-immutability", "Site", STEP, PERIOD, SEED,
                Map.of(ROOM_01, SEED), "{\"name\":\"Site\",\"rooms\":[]}", null, modes);
    }

    @Test
    void laterChangesToTheCallerListDoNotReachTheRecordedModes() {
        List<SiteRunConfiguration.RunRoomMode> caller = twoDistinguishableRooms();
        List<SiteRunConfiguration.RunRoomMode> expected = List.copyOf(caller);
        SiteRunConfiguration configuration = configurationWith(caller);
        String document = configuration.document();

        // The caller keeps its own list and does what it likes with it.
        caller.add(new SiteRunConfiguration.RunRoomMode("ROOM-C", "POWER_DRIVEN", "POWER_DRIVEN"));
        caller.set(0, new SiteRunConfiguration.RunRoomMode("ROOM-Z", "POWER_DRIVEN",
                "POWER_DRIVEN"));
        caller.clear();

        assertEquals(expected, configuration.roomModes(), "the component keeps what it was given");
        assertEquals(expected, configuration.effectiveModes().orElseThrow(),
                "and so does the accessor");
        assertEquals("ROOM-A", configuration.roomModes().getFirst().roomCode(), "in order");
        assertEquals("ROOM-B", configuration.roomModes().get(1).roomCode());
        assertEquals(document, configuration.document(), "and the document does not move either");
    }

    @Test
    void neitherAccessorLetsTheModesBeChanged() {
        SiteRunConfiguration configuration = configurationWith(twoDistinguishableRooms());
        List<SiteRunConfiguration.RunRoomMode> expected = twoDistinguishableRooms();

        assertThrows(UnsupportedOperationException.class,
                () -> configuration.roomModes().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> configuration.effectiveModes().orElseThrow().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> configuration.roomModes().add(new SiteRunConfiguration.RunRoomMode("ROOM-C",
                        "POWER_DRIVEN", "POWER_DRIVEN")));
        assertThrows(UnsupportedOperationException.class,
                () -> configuration.effectiveModes().orElseThrow().set(0,
                        new SiteRunConfiguration.RunRoomMode("ROOM-Z", "POWER_DRIVEN",
                                "POWER_DRIVEN")));

        assertEquals(expected, configuration.roomModes(), "a refused change leaves it intact");
        assertEquals(expected, configuration.effectiveModes().orElseThrow());
    }

    @Test
    void aDocumentWrittenAndReadBackHoldsItsModesJustAsTightly() {
        SiteRunConfiguration written = configurationWith(twoDistinguishableRooms());
        SiteRunConfiguration read = SiteRunConfiguration.parse(written.document());

        assertEquals(twoDistinguishableRooms(), read.roomModes());
        assertEquals(written.roomModes(), read.roomModes());
        assertThrows(UnsupportedOperationException.class, () -> read.roomModes().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> read.effectiveModes().orElseThrow().clear());
        assertEquals(twoDistinguishableRooms(), read.effectiveModes().orElseThrow());
        assertEquals(written.document(), read.document(), "a round trip changes nothing");
    }

    @Test
    void aDocumentWithoutModesKeepsItsAbsenceRatherThanAnEmptyList() {
        SiteRunConfiguration withoutModes = configurationWith(null);
        assertNull(withoutModes.roomModes(), "absent is not the same as empty");
        assertTrue(withoutModes.effectiveModes().isEmpty());

        // And it survives a round trip through the document, where versions 1 and 2 land.
        SiteRunConfiguration read = SiteRunConfiguration.parse(withoutModes.document());
        assertNull(read.roomModes());
        assertTrue(read.effectiveModes().isEmpty());
        assertDoesNotThrow(read::document);

        // An empty list is a different thing, and it is kept as the empty list it is.
        SiteRunConfiguration empty = configurationWith(new ArrayList<>());
        assertEquals(List.of(), empty.roomModes());
        assertTrue(empty.effectiveModes().isPresent());
        assertThrows(UnsupportedOperationException.class, () -> empty.roomModes().clear());
    }

    @Test
    void theWriterStillProducesTheCurrentVersionAndRefusesAnUnknownOne() {
        assertEquals(3, SiteRunConfiguration.VERSION);
        assertEquals(1, SiteRunConfiguration.OLDEST_READABLE_VERSION);
        org.junit.jupiter.api.Assertions.assertThrows(SiteArchiveException.class,
                () -> SiteRunConfiguration.parse("#" + SiteRunConfiguration.MAGIC + " "
                        + (SiteRunConfiguration.VERSION + 1) + " 0000\n{}\n"));
    }
}

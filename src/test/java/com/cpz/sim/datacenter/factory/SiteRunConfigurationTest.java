package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D14, kept well enough that a run can be set up again from what is on disk.
 *
 * <h2>How faithfulness is checked here</h2>
 * <p>Not by comparing fields - a definition is partly made of classes with no {@code equals} - but
 * by <b>running the site again from the restored declaration and the restored seed</b> and
 * demanding the same publications, tick for tick and bit for bit. Anything the copy had lost would
 * show up as different physics, which is the only kind of loss that matters.
 *
 * @author CPZ
 */
@Timeout(120)
class SiteRunConfigurationTest {

    private static final Path MULTIROOM = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // Recovery

    @Test
    void runsTheSiteAgainFromWhatIsOnDiskWithoutTheOriginalJson(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        Path root = directory.resolve("archive");
        List<String> original = new ArrayList<>();
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, Duration.ofMinutes(2)))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 4; tick++) {
                coordinator.step();
                original.add(dump(coordinator.lastSnapshot().orElseThrow()));
            }
        }

        // Everything the original came from is now out of reach, which is the point.
        SiteRunConfiguration configuration = new SiteArchiveReader(root).readRunConfiguration(runId);
        assertEquals(runId, configuration.runId());
        assertEquals(MINUTE, configuration.timeStep());
        assertEquals(Duration.ofMinutes(2), configuration.periodLength());
        assertEquals(SEED, configuration.globalSeed());
        assertEquals(RoomSeedPolicy.of(SEED).seedFor(ROOM_01), configuration.seedOf(ROOM_01));
        assertEquals(RoomSeedPolicy.of(SEED).seedFor(ROOM_02), configuration.seedOf(ROOM_02));

        DatacenterSiteDefinition restored = loadFrom(configuration, directory.resolve("restored"));
        List<String> again = new ArrayList<>();
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(restored, MINUTE,
                RoomSeedPolicy.of(configuration.globalSeed()), SiteHistoryPolicy.none())) {
            for (int tick = 0; tick < 4; tick++) {
                coordinator.step();
                again.add(dump(coordinator.lastSnapshot().orElseThrow()));
            }
        }

        assertEquals(original, again, "the restored run must produce the very same publications");
        assertEquals(2, restored.roomCount());
        assertEquals(List.of(ROOM_01, ROOM_02),
                restored.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
    }

    @Test
    void preservesASiteThatWasNeverAFileAtAll(@TempDir Path directory) throws IOException {
        // Built in code, loaded from nothing: the copy has to work the same way.
        DatacenterSiteDefinition site = programmatic();
        Path root = directory.resolve("archive");
        List<String> original = new ArrayList<>();
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, Duration.ofMinutes(2)))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 3; tick++) {
                coordinator.step();
                original.add(dump(coordinator.lastSnapshot().orElseThrow()));
            }
        }

        SiteRunConfiguration configuration = new SiteArchiveReader(root).readRunConfiguration(runId);
        DatacenterSiteDefinition restored = loadFrom(configuration, directory.resolve("restored"));
        List<String> again = new ArrayList<>();
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(restored, MINUTE,
                RoomSeedPolicy.of(configuration.globalSeed()), SiteHistoryPolicy.none())) {
            for (int tick = 0; tick < 3; tick++) {
                coordinator.step();
                again.add(dump(coordinator.lastSnapshot().orElseThrow()));
            }
        }

        assertEquals(original, again);
        assertEquals("programmatic site", configuration.siteName());
        assertEquals(List.of(new RoomCode("ROOM-CODE")),
                restored.rooms().stream().map(RoomScopedDatacenterDefinition::roomCode).toList());
    }

    @Test
    void writesTheConfigurationBeforeTheFirstUnitOfTheRun(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, MINUTE))) {
            String runId = coordinator.history().identity().runId();
            SiteArchiveReader reader = new SiteArchiveReader(root);
            coordinator.step();
            coordinator.drainArchive();
            // Nothing has been published yet, so nothing has been written at all.
            assertFalse(reader.hasRunConfiguration(runId));

            coordinator.step();
            coordinator.drainArchive();

            // The first unit is durable, and the configuration went down before it.
            assertTrue(reader.hasRunConfiguration(runId));
            assertEquals(List.of(0L), reader.periods(runId, ROOM_01));
            assertEquals(1L, coordinator.lastDurableTickIndex());
            assertEquals(runId, reader.readRunConfiguration(runId).runId());
        }
    }

    @Test
    void givesEachRunItsOwnConfigurationAcrossARestart(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String first;
        String second;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, MINUTE))) {
            first = coordinator.history().identity().runId();
            coordinator.step();
            coordinator.step();
            coordinator.restart();
            second = coordinator.history().identity().runId();
            coordinator.step();
            coordinator.step();
            coordinator.drainArchive();
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);

        assertNotEquals(first, second);
        assertEquals(first, reader.readRunConfiguration(first).runId());
        assertEquals(second, reader.readRunConfiguration(second).runId());
        // Same site and same seeds, different runs: the declarations match and the names do not.
        assertEquals(reader.readRunConfiguration(first).siteJson(),
                reader.readRunConfiguration(second).siteJson());
        assertEquals(reader.readRunConfiguration(first).seedOf(ROOM_01),
                reader.readRunConfiguration(second).seedOf(ROOM_01));
    }

    // Failure, retry and refusal

    @Test
    void failsTheWriteWhenTheConfigurationCannotBePublishedAndRetriesIt(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, MINUTE));
        String runId = coordinator.history().identity().runId();
        Files.createDirectories(root);
        Path blocked = root.resolve(SiteArchiveLayout.encode(runId, "runId"));
        Files.write(blocked, "not a directory".getBytes(StandardCharsets.UTF_8));

        coordinator.step();
        coordinator.step();
        assertThrows(SiteArchiveException.class, coordinator::drainArchive);

        // Nothing is durable while the configuration is not, which is the rule.
        assertEquals(0L, coordinator.lastDurableTickIndex());
        assertEquals(1, coordinator.pendingArchiveCount());

        Files.delete(blocked);
        assertTrue(coordinator.retryArchive());
        coordinator.close();

        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertTrue(reader.hasRunConfiguration(runId));
        assertEquals(runId, reader.readRunConfiguration(runId).runId());
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01));
    }

    @Test
    void refusesAConfigurationThatNoLongerMatchesItsOwnDigest(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2),
                SiteArchivePolicy.under(root, MINUTE))) {
            runId = coordinator.history().identity().runId();
            coordinator.step();
            coordinator.step();
            coordinator.drainArchive();
        }
        Path path = SiteArchiveLayout.runDirectory(root, runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        String document = Files.readString(path, StandardCharsets.UTF_8);
        SiteArchiveReader reader = new SiteArchiveReader(root);

        // Somebody edited the seed. The digest says so.
        Files.writeString(path, document.replace("\"globalSeed\" : " + SEED,
                "\"globalSeed\" : " + (SEED + 1L)), StandardCharsets.UTF_8);
        SiteArchiveException tampered = assertThrows(SiteArchiveException.class,
                () -> reader.readRunConfiguration(runId));
        assertTrue(tampered.getMessage().contains("digest"), tampered.getMessage());

        // Neither a document of another format nor one of another version is guessed at.
        Files.writeString(path, "hello\n{}\n", StandardCharsets.UTF_8);
        assertThrows(SiteArchiveException.class, () -> reader.readRunConfiguration(runId));
        // The version is the second token of the header, whatever this writer currently produces.
        Files.writeString(path, document.replaceFirst("^(#\\S+) \\d+ ", "$1 99 "),
                StandardCharsets.UTF_8);
        assertThrows(SiteArchiveException.class, () -> reader.readRunConfiguration(runId));
        Files.delete(path);
        assertThrows(SiteArchiveException.class, () -> reader.readRunConfiguration(runId));
        assertFalse(reader.hasRunConfiguration(runId));
    }

    @Test
    void verifiesItsOwnDocumentWithoutAnyFile() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-x");
        SiteRunConfiguration configuration = SiteRunConfiguration.of(site, identity,
                RoomSeedPolicy.of(SEED), SiteArchivePolicy.under(Path.of("/tmp/nowhere")));

        String document = configuration.document();
        SiteRunConfiguration back = SiteRunConfiguration.parse(document);

        assertEquals(configuration.runId(), back.runId());
        assertEquals(configuration.siteName(), back.siteName());
        assertEquals(configuration.timeStep(), back.timeStep());
        assertEquals(configuration.periodLength(), back.periodLength());
        assertEquals(configuration.globalSeed(), back.globalSeed());
        assertEquals(configuration.roomSeeds(), back.roomSeeds());
        assertEquals(configuration.siteJson(), back.siteJson());
        // Writing it twice gives the same bytes, which is what makes a retry idempotent.
        assertEquals(document, configuration.document());
        assertThrows(IllegalArgumentException.class, () -> configuration.seedOf(new RoomCode("X")));
        assertThrows(SiteArchiveException.class, () -> SiteRunConfiguration.parse("no body"));
    }

    @Test
    void writesNoConfigurationAtAllWithTheArchiveOff(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));

        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(0, 2))) {
            for (int tick = 0; tick < 3; tick++) coordinator.step();
            coordinator.drainArchive();
        }

        try (var entries = Files.list(directory)) {
            assertEquals(List.of("scenario"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    // Helpers

    /** Writes the stored declaration out and loads it with the loader everyone else uses. */
    private static DatacenterSiteDefinition loadFrom(SiteRunConfiguration configuration,
            Path directory) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve("recovered-site.json");
        Files.writeString(file, configuration.siteJson(), StandardCharsets.UTF_8);
        return new JsonDatacenterConfigLoader().loadSite(file);
    }

    private static DatacenterSiteDefinition programmatic() {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        DatacenterDefinition room = new DatacenterDefinition("built in code",
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-CODE", "Room built in code"),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(),
                base.cooling(), base.dataInputMode(), base.powerInputGranularity(),
                base.temperatureInputGranularity(), base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
        return new DatacenterSiteDefinition("programmatic site",
                List.of(new RoomScopedDatacenterDefinition(room)));
    }

    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder text = new StringBuilder(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                text.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        return text.toString();
    }
}

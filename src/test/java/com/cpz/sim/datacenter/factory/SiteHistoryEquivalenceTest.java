package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Modifier;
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
 * The whole of MS06, end to end, against things that do not share its code.
 *
 * <p>Three kinds of check live here. One compares a room's series with what the <b>traditional</b>
 * recorder records for the same room, built on its own engine with the same effective seed: a
 * reference that knows nothing about sites, windows or archives. One runs the same scenario twice
 * under different history and archive settings and demands that the simulation come out
 * identical, tick for tick and bit for bit. And one looks at the shape of the package from
 * outside, to make sure none of it became public API.
 *
 * @author CPZ
 */
@Timeout(120)
class SiteHistoryEquivalenceTest {

    private static final Path MULTIROOM = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // D1: one room against the traditional recorder

    @Test
    void recordsWhatTheTraditionalRecorderRecordsForTheSameRoom() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        RoomScopedDatacenterDefinition room = site.findRoom(ROOM_01).orElseThrow();
        DatacenterSiteDefinition single = new DatacenterSiteDefinition(site.name(), List.of(room));
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        TraditionalRoomReference reference =
                TraditionalRoomReference.of(room, MINUTE, seeds.seedFor(ROOM_01));

        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(single, MINUTE,
                seeds, new SiteHistoryPolicy(6, 12))) {
            for (int tick = 0; tick < 6; tick++) {
                coordinator.step();
                DatacenterSimulationStepSnapshot traditional = reference.step();
                long index = coordinator.lastCompletedTick().index();

                // The whole publication the window keeps is what the traditional recorder recorded.
                DatacenterSimulationStepSnapshot kept = coordinator.history()
                        .findSnapshot(index).orElseThrow().findRoom(ROOM_01).orElseThrow();
                assertEquals(StepSnapshotDump.of(traditional), StepSnapshotDump.of(kept),
                        "tick " + index);
                // And the reduced row is the projection of that same step, field for field.
                assertEquals(RoomOperationalProjection.project(ROOM_01, traditional),
                        coordinator.history().findPoint(index).orElseThrow()
                                .findRoom(ROOM_01).orElseThrow(), "tick " + index);
            }
            assertEquals(6L, coordinator.history().lastRecordedTickIndex());
            assertEquals(reference.currentTick(), coordinator.lastCompletedTick());
        }
    }

    // Heterogeneous rooms with repeated local codes

    @Test
    void keepsTwoRoomsWithRepeatedCodesApartAtEveryLevel() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(4, 10))) {
            for (int tick = 0; tick < 6; tick++) coordinator.step();
            SiteHistoryView history = coordinator.history();
            SiteHistoryQuery whole = SiteHistoryQuery.between(1L, 6L);

            // The rooms share aisle codes and rack locations and still answer differently.
            assertEquals(List.of("HA01", "HA02", "HA03", "HA04", "HA05"),
                    history.identity().aisleCodes(ROOM_01));
            assertEquals(List.of("HA01", "HA02", "HA03"), history.identity().aisleCodes(ROOM_02));
            List<AisleOperationalRow> first = values(history.aisleSeries(ROOM_01, "HA01", whole));
            List<AisleOperationalRow> second = values(history.aisleSeries(ROOM_02, "HA01", whole));
            assertEquals(6, first.size());
            assertEquals(6, second.size());
            assertNotEquals(first, second);
            assertNotEquals(first.get(0).installedServerCount(),
                    second.get(0).installedServerCount());
            RackLocation shared = new RackLocation("C01", new RackCode("R01"));
            assertNotEquals(values(history.rackSeries(ROOM_01, shared, SiteHistoryQuery.at(6L))),
                    values(history.rackSeries(ROOM_02, shared, SiteHistoryQuery.at(6L))));
            // The site is the sum of its rooms and of nothing else.
            SiteOperationalRow siteRow = values(history.siteSeries(SiteHistoryQuery.at(6L))).get(0);
            long installed = history.findPoint(6L).orElseThrow().rooms().stream()
                    .mapToLong(RoomOperationalRow::installedServerCount).sum();
            assertEquals(installed, siteRow.installedServerCount());
        }
    }

    // D17-D18: the history and the archive change nothing of the simulation

    @Test
    void changesNothingOfTheSimulationWhateverTheWindowsAndTheArchiveSay(@TempDir Path directory) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        List<String> bare = new ArrayList<>();
        List<String> loaded = new ArrayList<>();
        List<Long> bareTicks = new ArrayList<>();
        List<Long> loadedTicks = new ArrayList<>();

        try (DatacenterSiteCoordinator plain = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.none())) {
            for (int tick = 0; tick < 8; tick++) {
                plain.step();
                bareTicks.add(plain.lastCompletedTick().index());
                bare.add(dump(plain.lastSnapshot().orElseThrow()));
            }
            assertFalse(plain.archiveEnabled());
        }
        try (DatacenterSiteCoordinator archived = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(60, 525_600),
                SiteArchivePolicy.under(directory.resolve("archive"), Duration.ofMinutes(3)))) {
            for (int tick = 0; tick < 8; tick++) {
                archived.step();
                loadedTicks.add(archived.lastCompletedTick().index());
                loaded.add(dump(archived.lastSnapshot().orElseThrow()));
            }
            archived.drainArchive();
            assertTrue(archived.lastDurableTickIndex() > 0L);
        }

        // Same clock, same order, same snapshots - every number of them, bit for bit.
        assertEquals(bareTicks, loadedTicks);
        assertEquals(bare, loaded);
    }

    @Test
    void readsBackFromDiskWhatTheWindowAlreadyDropped(@TempDir Path directory) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 5),
                SiteArchivePolicy.under(root, Duration.ofMinutes(2)))) {
            runId = coordinator.history().identity().runId();
            for (int tick = 0; tick < 8; tick++) coordinator.step();
            coordinator.drainArchive();

            // Tick 1 is long gone from both windows.
            assertTrue(coordinator.history().findSnapshot(1L).isEmpty());
            assertTrue(coordinator.history().findPoint(1L).isEmpty());
            assertEquals(4L, coordinator.history().oldestReducedTickIndex().orElseThrow());
            SiteHistoryPage<ServerDetailSample> expired = coordinator.history().serverSeries(ROOM_01,
                    new ServerLocation("C01", new RackCode("R01"), "S01"),
                    SiteHistoryQuery.between(1L, 2L));
            assertTrue(expired.isEmpty());
            assertTrue(expired.outOfRetention());
            assertEquals(SiteHistoryDetail.SERVER, expired.detail());
        }

        // The disk still has it, with the detail the reduced window never kept.
        SiteArchiveReader reader = new SiteArchiveReader(root);
        SiteArchiveQueryResult answer = reader.serverRows(runId, ROOM_01,
                new ServerLocation("C01", new RackCode("R01"), "S01"), 1L, 2L);
        List<SiteArchiveRow> rows = answer.rows();
        assertEquals(2, rows.size());
        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(1L, rows.get(0).whole("tick_index"));
        assertEquals(60.0, rows.get(0).number("elapsed_seconds"));
        assertEquals(List.of(0L, 1L, 2L, 3L), reader.periods(runId, ROOM_01));
        assertEquals(List.of(0L, 1L, 2L, 3L),
                reader.inspect(runId, List.of(ROOM_01, ROOM_02), 0L, 3L).completeSitePeriods());
    }

    @Test
    void keepsTwoRunsApartOnDiskAndInMemory(@TempDir Path directory) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        Path root = directory.resolve("archive");
        SiteArchivePolicy archive = SiteArchivePolicy.under(root, Duration.ofMinutes(2));
        String firstRun;
        String secondRun;
        String afterRestart;

        try (DatacenterSiteCoordinator one = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 6), archive)) {
            firstRun = one.history().identity().runId();
            for (int tick = 0; tick < 4; tick++) one.step();
            one.restart();
            afterRestart = one.history().identity().runId();
            for (int tick = 0; tick < 2; tick++) one.step();
            one.drainArchive();
        }
        try (DatacenterSiteCoordinator two = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(2, 6), archive)) {
            secondRun = two.history().identity().runId();
            for (int tick = 0; tick < 4; tick++) two.step();
            two.drainArchive();
        }

        assertEquals(3, List.of(firstRun, afterRestart, secondRun).stream().distinct().count());
        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(afterRestart, firstRun, secondRun).stream().sorted().toList(),
                reader.runs());
        // Each run's files say which run they belong to, and the ticks start again at 1.
        for (String run : reader.runs())
            assertEquals(run, reader.read(run, ROOM_01, 0L).runId());
        assertEquals(1L, reader.read(afterRestart, ROOM_01, 0L).firstTickIndex());
        assertEquals(1L, reader.read(firstRun, ROOM_01, 0L).firstTickIndex());
    }

    @Test
    void keepsTheHistoryOfAFailedTickOutOfTheSeriesAndTheRestOfItIn(@TempDir Path directory) {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        SitePublicationObserver failing = new SitePublicationObserver() {

            @Override
            public void beforeAssembly(com.cpz.sim.foundation.time.SimulationTick tick) {
                if (tick.index() == 3L) throw new IllegalStateException("assembly refused");
            }
        };
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), failing, new SiteHistoryPolicy(4, 8),
                SiteArchivePolicy.under(directory.resolve("archive"), Duration.ofMinutes(2)))) {
            coordinator.step();
            coordinator.step();

            assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

            assertEquals(2L, coordinator.history().lastRecordedTickIndex());
            assertEquals(2, coordinator.history().reducedSize());
            assertTrue(coordinator.history().findPoint(3L).isEmpty());
            assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY,
                    coordinator.lastFailure().orElseThrow().phase());
            // The failed tick never reached the durable side either.
            coordinator.drainArchive();
            assertEquals(0, coordinator.pendingArchiveCount());
            assertTrue(coordinator.lastArchiveFailure().isEmpty());

            // A restart brings the site back and starts a new, empty series.
            coordinator.restart();
            assertEquals(0, coordinator.history().reducedSize());
            assertEquals(1L, coordinator.step().index());
        }
    }

    // Bounded storage, on small reproducible scenarios

    @Test
    void holdsExactlyWhatThePolicyAllowsOverALongerRun(@TempDir Path directory) {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Path root = directory.resolve("archive");
        int ticks = 240;
        try (DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(10, 30),
                SiteArchivePolicy.under(root, Duration.ofHours(1)))) {
            for (int tick = 0; tick < ticks; tick++) {
                coordinator.step();
                // The windows never grow past their bound, at any point of the run.
                assertTrue(coordinator.history().fullSize() <= 10);
                assertTrue(coordinator.history().reducedSize() <= 30);
                assertTrue(coordinator.pendingArchiveCount()
                        <= SiteDurableArchive.DEFAULT_QUEUE_CAPACITY);
            }
            coordinator.drainArchive();
            assertEquals(10, coordinator.history().fullSize());
            assertEquals(30, coordinator.history().reducedSize());
            assertEquals(211L, coordinator.history().oldestReducedTickIndex().orElseThrow());
            assertEquals(240L, coordinator.history().lastRecordedTickIndex());
            // Four whole hours on disk, with the fourth still open until the site closes.
            assertEquals(180L, coordinator.lastDurableTickIndex());
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);
        String runId = reader.runs().get(0);
        assertEquals(List.of(0L, 1L, 2L, 3L), reader.periods(runId, ROOM_01));
        SiteArchiveUnit hour = reader.read(runId, ROOM_01, 2L);
        assertEquals(60, hour.tickCount());
        assertEquals(121L, hour.firstTickIndex());
        assertEquals(180L, hour.lastTickIndex());
        assertEquals(60 * SiteArchiveScenario.serversPerRoom(),
                hour.rowsOf(SiteArchiveSchema.Section.SERVER_TICK).size());
        // The sizes are reported, never asserted against a threshold: they depend on the machine
        // and on the scenario, and MS06a.1 already measured them properly.
        assertTrue(unitBytes(root, runId) > 0L);
    }

    // The package stays internal

    @Test
    void publishesNoneOfTheInternalApi() {
        List<Class<?>> internal = List.of(
                SiteSeriesIdentity.class, RoomOperationalRow.class, RoomOperationalProjection.class,
                SiteOperationalRow.class, SiteSeriesPoint.class, SiteSeriesProjection.class,
                AisleOperationalRow.class, AisleOperationalProjection.class, SiteAisleCoverage.class,
                SiteHistoryPolicy.class, SiteHistoryDetail.class, SiteHistoryQuery.class,
                SiteHistorySample.class, SiteHistoryPage.class, ServerDetailSample.class,
                SiteHistoryStore.class, SiteHistoryView.class,
                SiteArchivePolicy.class, SiteArchivePeriod.class, SiteArchiveSchema.class,
                SiteArchiveText.class, SiteArchiveEncoder.class, SiteArchiveLayout.class,
                SiteArchiveWriter.class, SiteArchiveReader.class, SiteArchiveRow.class,
                SiteArchiveUnit.class, SiteArchivePublication.class, SiteArchiveWriteResult.class,
                SiteArchiveInspection.class, SiteArchiveException.class, SiteArchiveSink.class,
                SiteArchiveFailure.class, SiteDurableArchive.class);

        for (Class<?> type : internal)
            assertFalse(Modifier.isPublic(type.getModifiers()),
                    type.getSimpleName() + " became public API");
        assertEquals(34, internal.size());
        // The coordinator this all hangs off was package-private before MS06 and still is.
        assertFalse(Modifier.isPublic(DatacenterSiteCoordinator.class.getModifiers()));
        assertFalse(Modifier.isPublic(DatacenterSiteSnapshot.class.getModifiers()));
    }

    // Helpers

    private static <T> List<T> values(SiteHistoryPage<T> page) {
        return page.samples().stream().map(SiteHistorySample::value).toList();
    }

    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder text = new StringBuilder(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                text.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        text.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        text.append("servers=").append(snapshot.operational().servers()).append('\n');
        text.append("cooling=").append(snapshot.operational().cooling()).append('\n');
        return text.toString();
    }

    private static long unitBytes(Path root, String runId) {
        try (var files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (java.io.IOException unreadable) {
                    return 0L;
                }
            }).sum();
        } catch (java.io.IOException unreadable) {
            throw new IllegalStateException("could not measure " + root + " of " + runId,
                    unreadable);
        }
    }
}

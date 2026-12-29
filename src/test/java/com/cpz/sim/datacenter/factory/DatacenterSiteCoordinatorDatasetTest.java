package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.cpz.sim.datacenter.factory.SiteDatasetFixtures.START;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A site coordinated over recorded observations: preparation, the joint per-tick check, the normal
 * end, the three kinds of failure and the restart.
 *
 * <p>Workbooks are written into a temporary directory from the project's own blank template, so the
 * whole read, digest and close path runs on real files and the files can then be taken away.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorDatasetTest {

    @TempDir
    Path temporary;

    private static final Duration STEP = Duration.ofSeconds(1);
    private static final Instant COVERAGE_END = START.plusSeconds(12);
    private static final List<Integer> OFFSETS = List.of(0, 3, 6, 9);
    private static final Duration HOLD = Duration.ofSeconds(3);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");
    private static final long SEED = 1234L;

    // Fixtures

    /** One room of a run, with its declaration, its workbook and the entry that names it. */
    private record Room(DatacenterDefinition definition, Path workbook,
                        ReplayRoomSource source) { }

    private Room room(String code, DatacenterDataInputMode mode, double base) throws Exception {
        return room(code, mode, base, OFFSETS, HOLD);
    }

    private Room room(String code, DatacenterDataInputMode mode, double base,
            List<Integer> offsets, Duration hold) throws Exception {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code, mode);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS08-" + code, base,
                offsets, START, COVERAGE_END, rows -> { });
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, workbook, new ReplayRoomSource(mode, workbook,
                new RoomDatasetBinding("MS08-" + code, "CPZ-MS08", "v1", "P01"), hold));
    }

    private static DatacenterSiteDefinition site(List<Room> rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (Room room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room.definition()));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static SiteDatasetPlan plan(List<Room> rooms, int points) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Room room : rooms)
            entries.add(new SiteDatasetPlan.RoomEntry(
                    new RoomCode(room.definition().layout().room().code()), room.source()));
        return SiteDatasetPlan.of(START, points, STEP, entries);
    }

    private static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points) {
        return new DatacenterSiteCoordinator(site(rooms), STEP, RoomSeedPolicy.of(SEED),
                plan(rooms, points));
    }

    private static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points,
            SitePublicationObserver observer) {
        return new DatacenterSiteCoordinator(site(rooms), STEP, RoomSeedPolicy.of(SEED),
                plan(rooms, points), SiteHistoryPolicy.defaults(), SiteArchivePolicy.disabled(),
                observer, SiteOperationObserver.NONE);
    }

    private List<Room> twoRooms() throws Exception {
        return List.of(room("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                room("ROOM-02", DatacenterDataInputMode.POWER_DRIVEN, 55));
    }

    /**
     * Fault injection into an immutable, fully preflighted run. The per-tick check cannot fail
     * after a successful preparation unless the observations change underneath it, which values
     * cannot do, so the only way to exercise it is to replace the check itself.
     */
    private static void injectCoverage(DatacenterSiteCoordinator site, SiteDatasetCoverage coverage)
            throws Exception {
        Field field = DatacenterSiteCoordinator.class.getDeclaredField("coverage");
        field.setAccessible(true);
        field.set(site, coverage);
    }

    @SuppressWarnings("unchecked")
    private static Map<RoomCode, RoomSimulationSession> sessionsOf(DatacenterSiteCoordinator site)
            throws Exception {
        Field field = DatacenterSiteCoordinator.class.getDeclaredField("sessions");
        field.setAccessible(true);
        return (Map<RoomCode, RoomSimulationSession>) field.get(site);
    }

    /** A coverage over the same run whose second room loses one observation. */
    private SiteDatasetCoverage holedCoverage(List<Room> rooms, int points, int holeSeconds) {
        SiteDatasetPlan plan = plan(rooms, points);
        Map<RoomCode, RoomDatasetImport> imports = new LinkedHashMap<>();
        Map<RoomCode, com.cpz.sim.datacenter.model.Datacenter> models = new LinkedHashMap<>();
        for (int index = 0; index < rooms.size(); index++) {
            Room room = rooms.get(index);
            boolean last = index == rooms.size() - 1;
            CustomerDataset dataset = SiteDatasetFixtures.datasetFor(room.definition(),
                    "MS08-" + room.definition().layout().room().code(),
                    index == 0 ? 20 : 55, OFFSETS, START, COVERAGE_END,
                    values -> {
                        if (last) values.removeIf(value -> START.plusSeconds(holeSeconds).toString()
                                .equals(value.get("timestampUtc")));
                    });
            RoomDatasetImport imported =
                    SiteDatasetFixtures.importedFor(room.definition(), dataset, room.source());
            imports.put(imported.room(), imported);
            models.put(imported.room(), new DatacenterFactory().create(room.definition()));
        }
        return SiteDatasetCoverage.of(new SiteDatasetImport(plan, imports), models);
    }

    // Preparation

    @Test
    void aRunWhoseObservationsDoNotReachTheGridProducesNoCoordinator() throws Exception {
        List<Room> rooms = twoRooms();
        SiteDatasetAvailabilityException refused = assertThrows(
                SiteDatasetAvailabilityException.class, () -> coordinator(rooms, 13));
        assertEquals(SiteDatasetAvailabilityPhase.PREPARATION, refused.failure().phase());
        assertEquals(13, refused.failure().point());
    }

    @Test
    void aWorkbookThatDoesNotMatchItsDeclaredLinkProducesNoCoordinator() throws Exception {
        Room room = room("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20);
        Room mislabelled = new Room(room.definition(), room.workbook(),
                new ReplayRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        room.workbook(), new RoomDatasetBinding("OTHER", "CPZ-MS08", "v1"), HOLD));
        SiteDatasetImportException refused = assertThrows(SiteDatasetImportException.class,
                () -> coordinator(List.of(mislabelled), 4));
        assertEquals(SiteDatasetImportPhase.LINK, refused.diagnostics().getFirst().phase());
    }

    @Test
    void aPreparedRunStartsAtTheOriginWithNoSnapshot() throws Exception {
        try (DatacenterSiteCoordinator site = coordinator(twoRooms(), 12)) {
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertEquals(0L, site.lastCompletedTick().index());
            assertEquals(Duration.ZERO, site.lastCompletedTick().elapsedTime());
            assertTrue(site.lastSnapshot().isEmpty());
            assertTrue(site.history().fullSize() == 0);
            assertFalse(site.planCompleted());
            assertEquals(12, site.plan().orElseThrow().points());
            assertEquals(2, site.datasets().orElseThrow().importedRoomCount());
        }
    }

    // Advancing and the normal end

    @Test
    void theRunConfirmsExactlyItsPointsAndThenRefusesToAdvance() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4)) {
            for (int point = 1; point <= 4; point++) {
                assertEquals(point, site.step().index());
                assertFalse(site.planCompleted() && point < 4);
            }
            assertTrue(site.planCompleted());
            DatacenterSiteSnapshot last = site.lastSnapshot().orElseThrow();
            SimulationTick confirmed = site.lastCompletedTick();

            // Asking again, twice, changes nothing at all: not the state, not the tick, not the
            // snapshot instance, not the history, and no diagnosis is written.
            for (int attempt = 0; attempt < 2; attempt++) {
                IllegalStateException end = assertThrows(IllegalStateException.class, site::step);
                assertTrue(end.getMessage().contains("cannot advance past the end of its plan"),
                        end.getMessage());
                assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
                assertEquals(confirmed, site.lastCompletedTick());
                assertSame(last, site.lastSnapshot().orElseThrow());
                assertTrue(site.lastFailure().isEmpty());
                assertTrue(site.planCompleted());
            }
            assertEquals(4, site.history().fullSize());
        }
    }

    @Test
    void everyRoomReadsItsOwnObservationAtTheInstantOfTheGrid() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4)) {
            SiteDatasetImport datasets = site.datasets().orElseThrow();
            for (int point = 1; point <= 4; point++) {
                site.step();
                Instant query = datasets.plan().queryAt(point);
                assertEquals(START.plusSeconds(point - 1L), query);
                double observed = datasets.of(ROOM_01).orElseThrow().replay()
                        .observationAt(SHARED, query).number("utilizationFraction");
                DatacenterSimulationStepSnapshot captured =
                        site.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow();
                assertEquals(observed, captured.energySnapshot().servers().stream()
                        .filter(server -> SHARED.equals(new ServerLocation(server.column(),
                                server.rackCode(), server.slot())))
                        .findFirst().orElseThrow().utilization(), 1e-6, "point " + point);
            }
        }
    }

    // The joint check before any engine

    @Test
    void anUnusableObservationInTheLastRoomStopsTheFirstRoomFromAdvancing() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 12)) {
            site.step();
            site.step();
            SimulationTick confirmed = site.lastCompletedTick();
            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
            int historyBefore = site.history().fullSize();
            Map<RoomCode, Long> clocksBefore = clocks(site);

            // From here the second room has no observation at or before the next instant.
            injectCoverage(site, holedCoverage(rooms, 12, 0));

            DatacenterSiteCoordinationException failed =
                    assertThrows(DatacenterSiteCoordinationException.class, site::step);
            SiteStepFailure diagnosis = failed.failure();
            assertEquals(SiteStepFailurePhase.DATASET_PRECHECK, diagnosis.phase());
            assertEquals(List.of(), diagnosis.completedRooms());
            assertEquals(List.of(ROOM_01, ROOM_02), diagnosis.pendingRooms());
            assertEquals(List.of(), diagnosis.capturedRooms());
            assertEquals(confirmed, diagnosis.lastCompletedTick());
            assertEquals(SiteDatasetAvailabilityException.class, diagnosis.causeType());
            assertSame(failed.getCause(), failed.getCause());
            assertEquals(ROOM_02, ((SiteDatasetAvailabilityException) failed.getCause())
                    .failure().room());

            // Nothing moved: not a clock, not the publication, not the history.
            assertEquals(clocksBefore, clocks(site));
            assertEquals(confirmed, site.lastCompletedTick());
            assertSame(published, site.lastSnapshot().orElseThrow());
            assertEquals(historyBefore, site.history().fullSize());
            assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
            // And the site stays stopped.
            assertThrows(IllegalStateException.class, site::step);
            assertSame(diagnosis, site.lastFailure().orElseThrow());
        }
    }

    private static Map<RoomCode, Long> clocks(DatacenterSiteCoordinator site) throws Exception {
        Map<RoomCode, Long> clocks = new LinkedHashMap<>();
        sessionsOf(site).forEach((room, session) -> clocks.put(room, session.currentTick().index()));
        return clocks;
    }

    // The other two kinds of failure

    @Test
    void anExceptionAfterAPartialAdvanceNamesTheRoomItStoppedOn() throws Exception {
        List<Room> rooms = List.of(
                room("ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                room("ROOM-02", DatacenterDataInputMode.UTILIZATION_DRIVEN, 55));
        WorkloadReadObserver failing = (room, tick) -> {
            if (room.equals(ROOM_02) && tick.index() == 2)
                throw new IllegalStateException("injected room failure");
        };
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(site(rooms), STEP,
                RoomSeedPolicy.of(SEED), plan(rooms, 4), failing)) {
            assertEquals(1L, site.step().index());
            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
            DatacenterSiteCoordinationException failed =
                    assertThrows(DatacenterSiteCoordinationException.class, site::step);
            SiteStepFailure diagnosis = failed.failure();
            assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, diagnosis.phase());
            assertEquals(Optional.of(ROOM_02), diagnosis.room());
            assertEquals(List.of(ROOM_01), diagnosis.completedRooms());
            assertEquals(List.of(), diagnosis.pendingRooms());
            assertEquals(List.of(), diagnosis.capturedRooms());
            assertEquals(1L, site.lastCompletedTick().index());
            assertSame(published, site.lastSnapshot().orElseThrow());
            assertEquals(1, site.history().fullSize());
            assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        }
    }

    @Test
    void aCaptureThatFailsLeavesTheWholeAdvanceUnpublished() throws Exception {
        List<Room> rooms = twoRooms();
        SitePublicationObserver failing = new SitePublicationObserver() {
            @Override
            public void beforeCapture(RoomCode room, SimulationTick tick) {
                if (room.equals(ROOM_02) && tick.index() == 2)
                    throw new IllegalStateException("injected capture failure");
            }
        };
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4, failing)) {
            site.step();
            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
            SiteStepFailure diagnosis = assertThrows(DatacenterSiteCoordinationException.class,
                    site::step).failure();
            assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, diagnosis.phase());
            assertEquals(Optional.of(ROOM_02), diagnosis.room());
            assertEquals(List.of(ROOM_01, ROOM_02), diagnosis.completedRooms());
            assertEquals(List.of(ROOM_01), diagnosis.capturedRooms());
            assertEquals(1L, site.lastCompletedTick().index());
            assertSame(published, site.lastSnapshot().orElseThrow());
            assertEquals(1, site.history().fullSize());
        }
    }

    @Test
    void aPublicationThatFailsInMemoryLeavesNoPartialHistory() throws Exception {
        List<Room> rooms = twoRooms();
        SitePublicationObserver failing = new SitePublicationObserver() {
            @Override
            public void beforeHistoryRecord(SimulationTick tick) {
                if (tick.index() == 2) throw new IllegalStateException("injected history failure");
            }
        };
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4, failing)) {
            site.step();
            SiteStepFailure diagnosis = assertThrows(DatacenterSiteCoordinationException.class,
                    site::step).failure();
            assertEquals(SiteStepFailurePhase.HISTORY_RECORD, diagnosis.phase());
            assertEquals(List.of(ROOM_01, ROOM_02), diagnosis.capturedRooms());
            assertEquals(1L, site.lastCompletedTick().index());
            assertEquals(1, site.history().fullSize());
            assertEquals(1L, site.history().lastRecordedTickIndex());
        }
    }

    // Restart

    @Test
    void restartingAPartialRunReproducesItFromMemoryWithTheWorkbooksGone() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4)) {
            site.step();
            site.step();
            DatacenterSiteSnapshot atTwo = site.lastSnapshot().orElseThrow();

            for (Room room : rooms) Files.delete(room.workbook());
            for (Room room : rooms) assertFalse(Files.exists(room.workbook()));

            site.restart();
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertEquals(0L, site.lastCompletedTick().index());
            assertTrue(site.lastSnapshot().isEmpty(), "a restart publishes no snapshot");
            assertTrue(site.history().fullSize() == 0);
            assertFalse(site.planCompleted());

            // The first point again, exactly, and the same sequence as before.
            assertEquals(1L, site.step().index());
            assertEquals(2L, site.step().index());
            SingleRoomEquivalence.assertSameStep(atTwo.findRoom(ROOM_01).orElseThrow(),
                    site.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow(),
                    "ROOM-01 after restart");
            SingleRoomEquivalence.assertSameStep(atTwo.findRoom(ROOM_02).orElseThrow(),
                    site.lastSnapshot().orElseThrow().findRoom(ROOM_02).orElseThrow(),
                    "ROOM-02 after restart");
        }
    }

    @Test
    void restartingAConcludedRunOpensItAgainFromItsFirstPoint() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 2)) {
            site.step();
            site.step();
            assertTrue(site.planCompleted());
            for (Room room : rooms) Files.delete(room.workbook());

            site.restart();
            assertFalse(site.planCompleted());
            assertEquals(1L, site.step().index());
            assertEquals(2L, site.step().index());
            assertTrue(site.planCompleted());
            assertThrows(IllegalStateException.class, site::step);
        }
    }

    @Test
    void restartingAFailedRunClearsTheFailureAndReopensTheRun() throws Exception {
        List<Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4)) {
            site.step();
            injectCoverage(site, holedCoverage(rooms, 4, 0));
            assertThrows(DatacenterSiteCoordinationException.class, site::step);
            assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
            for (Room room : rooms) Files.delete(room.workbook());

            site.restart();
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertTrue(site.lastFailure().isEmpty());
            assertTrue(site.lastRestartFailure().isEmpty());
            // The rebuild recovered the real coverage, which the injected one had replaced.
            for (int point = 1; point <= 4; point++) assertEquals(point, site.step().index());
        }
    }

    @Test
    void aFailedRestartKeepsTheRunItCouldNotReplace() throws Exception {
        List<Room> rooms = twoRooms();
        SitePublicationObserver failing = new SitePublicationObserver() {
            @Override
            public void beforeRestartStage(SiteRestartFailurePhase stage) {
                if (stage == SiteRestartFailurePhase.ASSEMBLY)
                    throw new IllegalStateException("injected restart failure");
            }
        };
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4, failing)) {
            site.step();
            SimulationTick confirmed = site.lastCompletedTick();
            DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

            assertThrows(IllegalStateException.class, site::restart);
            assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
            assertEquals(SiteRestartFailurePhase.ASSEMBLY,
                    site.lastRestartFailure().orElseThrow().phase());
            assertEquals(confirmed, site.lastCompletedTick());
            assertSame(published, site.lastSnapshot().orElseThrow());
            assertTrue(site.lastFailure().isEmpty(), "a failed restart is not a failed advance");
        }
    }

    // The archive of a replaying run

    @Test
    void aReplayingRunArchivesAndClosesWithoutLosingWhatItOwes() throws Exception {
        List<Room> rooms = twoRooms();
        Path durable = temporary.resolve("archive");
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(site(rooms), STEP,
                RoomSeedPolicy.of(SEED), plan(rooms, 4), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(durable, Duration.ofSeconds(2)),
                SitePublicationObserver.NONE, SiteOperationObserver.NONE);
        try (site) {
            assertTrue(site.archiveEnabled());
            for (int point = 1; point <= 4; point++) site.step();
            site.drainArchive();
            assertEquals(0, site.pendingArchiveCount(), "nothing is left queued");
            // Whole periods are what reaches disk, so the last open one is still in hand here.
            assertTrue(site.lastDurableTickIndex() >= 2, "at least the closed periods are durable");
            assertTrue(site.lastArchiveFailure().isEmpty());
        }
        assertTrue(site.isClosed());
        assertEquals(0, site.pendingArchiveCount(), "closing drains what the run still owed");
        assertTrue(site.lastArchiveFailure().isEmpty(), "closing lost nothing");
        assertEquals(4L, site.lastDurableTickIndex(), "closing writes the period still open");
        assertTrue(Files.exists(durable), "the durable copy of the run was written");
    }

    @Test
    void aSiteWithNoPlanIsUnchangedAndNeverCompletes() {
        DatacenterSiteDefinition declared = new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(SiteDatasetFixtures.compositionRoom(
                        "ROOM-01", DatacenterDataInputMode.UTILIZATION_DRIVEN))));
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(declared, STEP,
                RoomSeedPolicy.of(SEED))) {
            assertTrue(site.plan().isEmpty());
            assertTrue(site.datasets().isEmpty());
            for (int tick = 1; tick <= 20; tick++) assertEquals(tick, site.step().index());
            assertFalse(site.planCompleted());
            assertDoesNotThrow(site::step);
        }
    }
}

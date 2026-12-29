package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.START;
import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.STEP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One permanent run of the whole feature, end to end, over resources the project produces itself.
 *
 * <p>Two rooms, two real workbooks written from the project's blank template into a temporary
 * directory, one common grid, both server modes, the normal end, a mixed generated room against
 * its own control, a targeted order, a restart with the files deleted, and the trace of what each
 * server was given. It stands in for the distributed scenario without depending on it.
 *
 * @author CPZ
 */
class SiteDatasetEndToEndTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");
    private static final ServerLocation NEIGHBOUR = new ServerLocation("C01", "R01", "S02");
    private static final int POINTS = 12;

    /**
     * The whole run, in both combinations of the two server modes.
     *
     * <p>The expected selections are the ones the generating rule produces: the first room is
     * sampled every three seconds and holds three, the second every two and holds two, so over a
     * one-second grid they fall out of step with each other in a way a single room never shows.
     */
    @ParameterizedTest
    @CsvSource({"POWER_DRIVEN, UTILIZATION_DRIVEN", "UTILIZATION_DRIVEN, POWER_DRIVEN"})
    void theWholeRunReplaysBothRoomsOnOneGridAndThenStops(DatacenterDataInputMode first,
            DatacenterDataInputMode second) throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01", first, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02", second, 55,
                        List.of(0, 2, 4, 6, 8, 10), Duration.ofSeconds(2), values -> { }));

        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, POINTS)) {
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertTrue(site.lastSnapshot().isEmpty());

            for (int point = 1; point <= POINTS; point++) {
                SimulationTick tick = site.step();
                assertEquals(point, tick.index());
                assertEquals(STEP.multipliedBy(point), tick.elapsedTime());
                assertEquals(STEP, tick.deltaTime());

                // The first room's observation is the latest at or before the point, held three
                // seconds; the second room's, held two.
                assertEquals(START.plusSeconds(3L * ((point - 1) / 3)),
                        site.trace(ROOM_01, SHARED, point).orElseThrow().sourceUtc(),
                        "ROOM-01 at point " + point);
                assertEquals(START.plusSeconds(2L * ((point - 1) / 2)),
                        site.trace(ROOM_02, SHARED, point).orElseThrow().sourceUtc(),
                        "ROOM-02 at point " + point);
                assertEquals(START.plusSeconds(point - 1L),
                        site.trace(ROOM_01, SHARED, point).orElseThrow().requestedUtc());
            }

            // The end is normal, and repeating it changes nothing.
            assertTrue(site.planCompleted());
            DatacenterSiteSnapshot last = site.lastSnapshot().orElseThrow();
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(IllegalStateException.class, site::step);
                assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
                assertEquals(POINTS, site.lastCompletedTick().index());
                assertSame(last, site.lastSnapshot().orElseThrow());
                assertTrue(site.lastFailure().isEmpty());
            }
            // Nor does reading.
            site.history().siteSeries(SiteHistoryQuery.between(1, POINTS));
            site.trace(ROOM_02, SHARED, 1);
            assertEquals(POINTS, site.lastCompletedTick().index());
            assertSame(last, site.lastSnapshot().orElseThrow());
            assertEquals(POINTS, site.history().fullSize());
        }
    }

    @Test
    void aMixedRunLeavesItsGeneratedRoomExactlyAsAGeneratedRunWouldHaveIt() throws Exception {
        List<SiteDatasetRunScenario.Room> mixed = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20),
                SiteDatasetRunScenario.generated("ROOM-02",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN));

        List<String> observed = new ArrayList<>();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(mixed, 6)) {
            // One targeted order before the first tick, on the replayed room only.
            site.powerOffServer(ROOM_01, SHARED);
            for (int point = 1; point <= 6; point++) {
                site.step();
                observed.add(StepSnapshotDump.of(
                        site.lastSnapshot().orElseThrow().findRoom(ROOM_02).orElseThrow()));
            }

            // The observation is there and was not taken; the result is zero; the neighbour is not.
            SiteDatasetTrace off = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            assertEquals(150.0, off.observation().number("electricalPowerWatts"), 1e-9);
            assertFalse(off.wasConsumed());
            assertEquals(0.0, off.resultPowerWatts());
            assertEquals(HardwareStatus.OFFLINE, off.status());
            assertTrue(site.trace(ROOM_01, NEIGHBOUR, 1).orElseThrow().wasConsumed());
        }

        // The control: the same generated room, same seed, no plan and no order.
        List<String> control = new ArrayList<>();
        try (DatacenterSiteCoordinator reference = new DatacenterSiteCoordinator(
                SiteDatasetRunScenario.site(List.of(SiteDatasetRunScenario.generated("ROOM-02",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN))),
                STEP, RoomSeedPolicy.of(SiteDatasetRunScenario.SEED))) {
            for (int point = 1; point <= 6; point++) {
                reference.step();
                control.add(StepSnapshotDump.of(
                        reference.lastSnapshot().orElseThrow().findRoom(ROOM_02).orElseThrow()));
            }
        }
        for (int point = 0; point < observed.size(); point++)
            assertEquals(control.get(point), observed.get(point), "generated room at point "
                    + (point + 1) + ", first difference at "
                    + SingleRoomEquivalence.firstDifference(control.get(point), observed.get(point)));
    }

    @Test
    void theRunIsRebuiltFromMemoryAfterItsWorkbooksAreGone() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02",
                        DatacenterDataInputMode.POWER_DRIVEN, 55));
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            for (int point = 1; point <= 6; point++) site.step();
            DatacenterSiteSnapshot before = site.lastSnapshot().orElseThrow();

            for (SiteDatasetRunScenario.Room room : rooms) Files.delete(room.workbook());
            site.restart();
            assertEquals(0L, site.lastCompletedTick().index());
            assertTrue(site.lastSnapshot().isEmpty());
            for (int point = 1; point <= 6; point++) site.step();

            for (RoomCode room : List.of(ROOM_01, ROOM_02))
                SingleRoomEquivalence.assertSameStep(before.findRoom(room).orElseThrow(),
                        site.lastSnapshot().orElseThrow().findRoom(room).orElseThrow(),
                        room.value() + " after a restart from memory");
        }
    }
}

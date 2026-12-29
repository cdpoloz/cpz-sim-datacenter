package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The aggregate figures and the history of a run driven by recorded observations, checked against
 * values this test computes for itself.
 *
 * @author CPZ
 */
class SiteDatasetAggregateTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");
    private static final double SECONDS_PER_HOUR = 3600.0;

    private List<SiteDatasetRunScenario.Room> twoPowerRooms() throws Exception {
        return List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02",
                        DatacenterDataInputMode.POWER_DRIVEN, 30));
    }

    /** The sum of the electrical power of every server of every room, computed here. */
    private static double itPowerOf(DatacenterSiteSnapshot snapshot) {
        double total = 0.0;
        for (DatacenterSimulationStepSnapshot room : snapshot.rooms().values())
            for (ServerEnergySnapshot server : room.energySnapshot().servers())
                total += server.currentPowerWatts();
        return total;
    }

    @Test
    void theSiteFiguresAgreeWithTheRoomsAndTheServersBehindThem() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoPowerRooms(), 6)) {
            for (int tick = 1; tick <= 6; tick++) {
                site.step();
                DatacenterSiteSnapshot snapshot = site.lastSnapshot().orElseThrow();
                SiteOperationalSnapshot aggregate = snapshot.operational();
                SiteElectricalSnapshot electrical = aggregate.electrical();

                assertEquals(itPowerOf(snapshot), electrical.currentItPowerWatts(), 1e-6,
                        "tick " + tick + ": the site IT power is the servers behind it");
                assertEquals(electrical.currentItPowerWatts() + electrical.coolingPowerWatts(),
                        electrical.totalFacilityPowerWatts(), 1e-6);
                assertEquals(electrical.totalFacilityPowerWatts() / electrical.currentItPowerWatts(),
                        electrical.pue(), 1e-9);
                assertEquals(electrical.consumedFacilityEnergyWh() / electrical.consumedItEnergyWh(),
                        electrical.energyPue(), 1e-9);

                double roomsIt = 0.0;
                double roomsEnergy = 0.0;
                for (DatacenterSimulationStepSnapshot room : snapshot.rooms().values()) {
                    roomsIt += room.energySnapshot().totalItPowerWatts();
                    roomsEnergy += room.energySnapshot().consumedEnergyWh();
                }
                assertEquals(roomsIt, electrical.currentItPowerWatts(), 1e-6);
                assertEquals(roomsEnergy, electrical.consumedItEnergyWh(), 1e-6);
                assertEquals(2L * SiteDatasetFixtures.compositionRoom("ROOM-01",
                                DatacenterDataInputMode.POWER_DRIVEN).servers().size(),
                        aggregate.servers().installedServerCount());
            }
        }
    }

    @Test
    void theEnergyOfATickIsItsPowerTimesTheStep() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoPowerRooms(), 4)) {
            // The first three points all select the observation of the origin, so the power is the
            // same on all three and the energy grows by exactly one tick's worth each time.
            site.step();
            double after1 = site.lastSnapshot().orElseThrow().operational().electrical()
                    .consumedItEnergyWh();
            double power = site.lastSnapshot().orElseThrow().operational().electrical()
                    .currentItPowerWatts();
            site.step();
            double after2 = site.lastSnapshot().orElseThrow().operational().electrical()
                    .consumedItEnergyWh();
            site.step();
            double after3 = site.lastSnapshot().orElseThrow().operational().electrical()
                    .consumedItEnergyWh();

            double expected = power * SiteDatasetRunScenario.STEP.toSeconds() / SECONDS_PER_HOUR;
            assertEquals(expected, after2 - after1, expected * 1e-9);
            assertEquals(expected, after3 - after2, expected * 1e-9);
            assertEquals(power, site.lastSnapshot().orElseThrow().operational().electrical()
                    .currentItPowerWatts(), 1e-9, "the same observation three ticks running");
        }
    }

    @Test
    void anOfflineServerIsCountedAndContributesNothing() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoPowerRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 4)) {
            site.step();
            double before = site.lastSnapshot().orElseThrow().operational().electrical()
                    .currentItPowerWatts();
            long installed = site.lastSnapshot().orElseThrow().operational().servers()
                    .installedServerCount();

            site.powerOffServer(ROOM_01, SHARED);
            site.step();
            SiteOperationalSnapshot after = site.lastSnapshot().orElseThrow().operational();
            // The observation of the second point is the same as the first, so the only change is
            // the one server that stopped consuming.
            assertEquals(before - 150.0, after.electrical().currentItPowerWatts(), 1e-3);
            assertEquals(installed, after.servers().installedServerCount(),
                    "an offline server is still installed");
            assertEquals(1L, after.servers().offlineServerCount());
            assertEquals(itPowerOf(site.lastSnapshot().orElseThrow()),
                    after.electrical().currentItPowerWatts(), 1e-6);
        }
    }

    // The history of a replaying run

    @Test
    void theWindowsKeepWhatThePolicySaysAndTheSeriesFollowTheGrid() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoPowerRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 8,
                new SiteHistoryPolicy(3, 6), SiteArchivePolicy.disabled())) {
            for (int tick = 1; tick <= 8; tick++) site.step();
            SiteHistoryView history = site.history();

            assertEquals(3, history.fullSize());
            assertEquals(6, history.reducedSize());
            assertEquals(8L, history.lastRecordedTickIndex());
            assertEquals(6L, history.oldestFullTickIndex().orElseThrow());
            assertEquals(3L, history.oldestReducedTickIndex().orElseThrow());
            assertTrue(history.findSnapshot(8).isPresent());
            assertTrue(history.findSnapshot(5).isEmpty(), "out of the full window");
            assertTrue(history.findPoint(3).isPresent(), "still in the reduced window");
            assertTrue(history.findPoint(2).isEmpty());

            // The site series over the reduced window, in order and with the grid's elapsed time.
            SiteHistoryPage<SiteOperationalRow> page =
                    history.siteSeries(SiteHistoryQuery.between(3, 8));
            assertEquals(6, page.samples().size());
            assertTrue(page.complete());
            for (int index = 0; index < page.samples().size(); index++) {
                SiteOperationalRow row = page.samples().get(index).value();
                long tick = 3L + index;
                assertEquals(tick, row.tickIndex());
                assertEquals(tick * SiteDatasetRunScenario.STEP.toSeconds(), row.elapsedSeconds(),
                        1e-9, "elapsed time is step times tick");
            }

            // A window that reaches before what is retained says so instead of inventing rows.
            SiteHistoryPage<SiteOperationalRow> old =
                    history.siteSeries(SiteHistoryQuery.between(1, 2));
            assertTrue(old.isEmpty());
            assertTrue(old.outOfRetention());
            SiteHistoryPage<SiteOperationalRow> ahead =
                    history.siteSeries(SiteHistoryQuery.between(9, 10));
            assertTrue(ahead.isEmpty());
            assertTrue(ahead.beyondLastRecorded());
        }
    }

    @Test
    void eachRoomHasItsOwnSeriesAndItsOwnServerDetail() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoPowerRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6,
                new SiteHistoryPolicy(6, 6), SiteArchivePolicy.disabled())) {
            for (int tick = 1; tick <= 6; tick++) site.step();
            SiteHistoryView history = site.history();

            Map<RoomCode, Double> firstPower = new java.util.LinkedHashMap<>();
            for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
                SiteHistoryPage<RoomOperationalRow> page =
                        history.roomSeries(room, SiteHistoryQuery.between(1, 6));
                assertEquals(6, page.samples().size(), room.value());
                assertTrue(page.subjectKnown());
                firstPower.put(room, page.samples().getFirst().value().currentItPowerWatts());
                assertEquals(room, page.samples().getFirst().value().roomCode());
            }
            // The two rooms replay different observations, so their series differ.
            assertFalse(firstPower.get(ROOM_01).equals(firstPower.get(ROOM_02)));

            SiteHistoryPage<ServerDetailSample> detail =
                    history.serverSeries(ROOM_01, SHARED, SiteHistoryQuery.between(1, 3));
            assertEquals(3, detail.samples().size());
            assertTrue(detail.subjectKnown());
            // The detail carries the very figure the trace reports as the result.
            assertEquals(site.trace(ROOM_01, SHARED, 1).orElseThrow().resultPowerWatts(),
                    detail.samples().getFirst().value().energy().currentPowerWatts(), 1e-6);

            // A server the room does not install is reported as unknown, not as empty.
            SiteHistoryPage<ServerDetailSample> unknown = history.serverSeries(ROOM_01,
                    new ServerLocation("C09", "R09", "S09"), SiteHistoryQuery.between(1, 3));
            assertFalse(unknown.subjectKnown());
        }
    }

    @Test
    void aRestartOpensAnEmptyHistoryForANewRun() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoPowerRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            for (int tick = 1; tick <= 4; tick++) site.step();
            String first = site.history().identity().runId();
            assertEquals(4, site.history().fullSize());

            site.restart();
            assertEquals(0, site.history().fullSize());
            assertEquals(0, site.history().reducedSize());
            assertFalse(first.equals(site.history().identity().runId()));
        }
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the history and the durable archive say about a run that was intervened in.
 *
 * <p>MS06 decided the windows, the formats, the limits, the queue and the durability barriers, and
 * none of that is re-tested here. What is tested is that an intervention <b>fits</b> inside them:
 * the same number of rows, the same columns, the same identity rules and the same coverage as a run
 * nobody touched, with different values where the order really changed something.
 *
 * <p>Two detail levels answer different questions, and a reduced series is never asked for a field
 * it does not store: it keeps the site, the rooms and the aisles, and a server or a rack is only
 * answerable while the full window still holds that tick, or from the archive.
 *
 * @author CPZ
 */
class DatacenterSiteOperationHistoryTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    /** A site with deliberately small windows: two whole publications and six reduced points. */
    private static DatacenterSiteCoordinator smallWindows() {
        return new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(SEED),
                new SiteHistoryPolicy(2, 6));
    }

    private static void intervene(DatacenterSiteCoordinator site) {
        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        site.powerOffServer(ROOM_01, SiteOperationMatrix.SERVER);
    }

    // 1. Small windows: the same shape, intervened or not

    @Test
    void shouldKeepTheSameWindowsAsARunNobodyTouched() {
        DatacenterSiteCoordinator intervened = smallWindows();
        DatacenterSiteCoordinator control = smallWindows();

        for (int tick = 1; tick <= 8; tick++) {
            if (tick == 4) intervene(intervened);
            intervened.step();
            control.step();
        }

        assertEquals(control.history().fullSize(), intervened.history().fullSize());
        assertEquals(2, intervened.history().fullSize(), "the full window holds what the policy says");
        assertEquals(control.history().reducedSize(), intervened.history().reducedSize());
        assertEquals(6, intervened.history().reducedSize());
        assertEquals(control.history().oldestFullTickIndex(),
                intervened.history().oldestFullTickIndex());
        assertEquals(control.history().oldestReducedTickIndex(),
                intervened.history().oldestReducedTickIndex());
        assertEquals(8L, intervened.history().lastRecordedTickIndex());
        assertTrue(intervened.history().findSnapshot(6L).isEmpty(), "and evicts exactly the same ticks");
        assertTrue(intervened.history().findPoint(2L).isEmpty());
    }

    @Test
    void shouldDifferFromTheControlOnlyInTheValuesTheOrderChanged() {
        DatacenterSiteCoordinator intervened = smallWindows();
        DatacenterSiteCoordinator control = smallWindows();
        for (int tick = 1; tick <= 3; tick++) {
            intervened.step();
            control.step();
        }
        intervene(intervened);
        for (int tick = 4; tick <= 6; tick++) {
            intervened.step();
            control.step();
        }

        SiteHistoryPage<RoomOperationalRow> touched =
                intervened.history().roomSeries(ROOM_01, SiteHistoryQuery.between(4L, 6L));
        SiteHistoryPage<RoomOperationalRow> touchedControl =
                control.history().roomSeries(ROOM_01, SiteHistoryQuery.between(4L, 6L));
        assertEquals(touchedControl.samples().size(), touched.samples().size(), "same number of rows");
        assertEquals(SiteHistoryDetail.ROOM, touched.detail());
        for (int i = 0; i < touched.samples().size(); i++) {
            assertEquals(touchedControl.samples().get(i).tickIndex(), touched.samples().get(i).tickIndex());
            assertNotEquals(touchedControl.samples().get(i).value(), touched.samples().get(i).value(),
                    "the intervened room really differs at tick "
                            + touched.samples().get(i).tickIndex());
        }

        assertEquals(control.history().roomSeries(ROOM_02, SiteHistoryQuery.between(4L, 6L)).samples(),
                intervened.history().roomSeries(ROOM_02, SiteHistoryQuery.between(4L, 6L)).samples(),
                "and the untouched room is identical, row for row");
    }

    // 2. The reduced series is not asked for what it does not store

    @Test
    void shouldAnswerReducedDetailForSiteRoomsAndAislesBeyondTheFullWindow() {
        DatacenterSiteCoordinator site = smallWindows();
        for (int tick = 1; tick <= 3; tick++) site.step();
        intervene(site);
        for (int tick = 4; tick <= 6; tick++) site.step();

        // Tick 2 has left the full window and is still in the reduced one.
        assertTrue(site.history().findSnapshot(2L).isEmpty());
        assertTrue(site.history().findPoint(2L).isPresent());

        assertFalse(site.history().siteSeries(SiteHistoryQuery.at(2L)).samples().isEmpty(),
                "the site level is stored in the reduced point");
        assertFalse(site.history().roomSeries(ROOM_01, SiteHistoryQuery.at(2L)).samples().isEmpty(),
                "and so is each room");
        assertFalse(site.history().aisleSeries(ROOM_01, "HA01", SiteHistoryQuery.at(2L)).samples()
                        .isEmpty(), "and each aisle");

        SiteHistoryPage<ServerDetailSample> server = site.history().serverSeries(ROOM_01,
                SiteOperationMatrix.SERVER, SiteHistoryQuery.at(2L));
        assertTrue(server.samples().isEmpty(),
                "a reduced point stores no per-server detail, so none is invented for it");
        assertEquals(SiteHistoryDetail.SERVER, server.detail(), "the level asked for is still reported");
        assertTrue(server.subjectKnown(), "and the server is a real one of that room");
    }

    @Test
    void shouldAnswerFullDetailForTheTicksTheFullWindowStillHolds() {
        DatacenterSiteCoordinator site = smallWindows();
        for (int tick = 1; tick <= 3; tick++) site.step();
        intervene(site);
        site.step();
        site.step();

        SiteHistoryPage<ServerDetailSample> server = site.history().serverSeries(ROOM_01,
                SiteOperationMatrix.SERVER, SiteHistoryQuery.between(4L, 5L));

        assertEquals(2, server.samples().size(), "both ticks of the full window answer");
        for (SiteHistorySample<ServerDetailSample> sample : server.samples())
            assertEquals(HardwareStatus.OFFLINE, sample.value().health().status(),
                    "tick " + sample.tickIndex() + ": the order is visible at server detail");
    }

    // 3. Identity repeated across rooms

    @Test
    void shouldKeepTheTwoRoomsApartWhenTheSubjectIdentityRepeats() {
        DatacenterSiteCoordinator site = smallWindows();
        site.step();
        site.powerOffServer(ROOM_01, SiteOperationMatrix.SERVER);
        site.step();

        // The very same ServerLocation exists in both rooms; only the room filter tells them apart.
        SiteHistoryPage<ServerDetailSample> first = site.history()
                .serverSeries(ROOM_01, SiteOperationMatrix.SERVER, SiteHistoryQuery.at(2L));
        SiteHistoryPage<ServerDetailSample> second = site.history()
                .serverSeries(ROOM_02, SiteOperationMatrix.SERVER, SiteHistoryQuery.at(2L));

        assertTrue(first.subjectKnown());
        assertTrue(second.subjectKnown());
        assertEquals(HardwareStatus.OFFLINE, first.samples().getFirst().value().health().status());
        assertNotEquals(HardwareStatus.OFFLINE, second.samples().getFirst().value().health().status(),
                "the same position in the other room was never addressed");
    }

    @Test
    void shouldReportAnUnknownSubjectWithoutInventingRows() {
        DatacenterSiteCoordinator site = smallWindows();
        site.step();
        site.step();

        SiteHistoryPage<ServerDetailSample> unknown = site.history().serverSeries(ROOM_01,
                new ServerLocation("C99", "R99", "S99"), SiteHistoryQuery.at(2L));
        SiteHistoryPage<RackOperationalSnapshot> rack = site.history().rackSeries(ROOM_01,
                new RackLocation("C99", "R99"), SiteHistoryQuery.at(2L));

        assertFalse(unknown.subjectKnown(), "a position the room does not install is not a subject");
        assertTrue(unknown.samples().isEmpty());
        assertFalse(rack.subjectKnown());
        assertTrue(rack.samples().isEmpty());
    }

    // 4. Coverage of a window the history no longer holds

    @Test
    void shouldReportTheRetainedRangeRatherThanPretendingToCoverTheWholeQuery() {
        DatacenterSiteCoordinator site = smallWindows();
        intervene(site);
        for (int tick = 1; tick <= 10; tick++) site.step();

        SiteHistoryPage<SiteOperationalRow> page =
                site.history().siteSeries(SiteHistoryQuery.between(1L, 10L));

        assertEquals(10L, page.newestRetainedTickIndex());
        assertEquals(5L, page.oldestRetainedTickIndex(), "six reduced points end at tick 10");
        assertEquals(6, page.samples().size(), "and only those are answered");
        assertEquals(5L, page.samples().getFirst().tickIndex());
        assertEquals(SiteHistoryQuery.between(1L, 10L), page.requested(),
                "the query asked for is reported back unchanged");
    }

    // 5. The durable archive of a run that was intervened in

    @Test
    void shouldWriteTheInterventionIntoTheDurableArchiveWithoutChangingItsShape(
            @TempDir Path directory) {
        Path root = directory.resolve("archive");
        String runId;
        // Two ticks of 30 s per period: the period limit is reached twice during the run, and the
        // last period is left partial so that closing is what publishes it.
        Duration period = Duration.ofMinutes(1);
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(1, 1),
                SiteArchivePolicy.under(root, period), SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            site.step();
            site.step();
            intervene(site);
            site.step();
            site.step();
            site.step();
        }

        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(List.of(runId), reader.runs(), "one run, under its own identity");
        assertEquals(List.of(ROOM_01, ROOM_02), reader.rooms(runId), "both rooms, in declaration order");

        SiteRunConfiguration configuration = reader.readRunConfiguration(runId);
        assertEquals(STEP, configuration.timeStep(), "the original configuration, not the intervened one");
        assertEquals(period, configuration.periodLength());
        assertEquals(SEED, configuration.globalSeed());
        assertEquals(2, configuration.roomSeeds().size());

        List<Long> periods = reader.periods(runId, ROOM_01);
        assertEquals(List.of(0L, 1L, 2L), periods,
                "two whole periods and the partial one the close published");
        SiteArchiveUnit partial = reader.read(runId, ROOM_01, 2L);
        assertEquals(ROOM_01, partial.room());
        assertEquals(STEP, partial.timeStep());

        // The order is visible where the server rows live, and nowhere else was invented.
        SiteArchiveQueryResult rows = reader.serverRows(runId, ROOM_01, SiteOperationMatrix.SERVER,
                1L, 5L);
        assertEquals(5, rows.rows().size(), "one row per confirmed tick, no more and no fewer");
        assertEquals(List.of("OK", "OK", "OFFLINE", "OFFLINE", "OFFLINE"),
                rows.rows().stream().map(row -> row.field("status")).toList(),
                "the order shows from the tick that confirmed it, and never earlier");
    }

    @Test
    void shouldWriteGzippedCsvUnitsForAnInterventionRun(@TempDir Path directory) throws Exception {
        Path root = directory.resolve("archive");
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(1, 1),
                SiteArchivePolicy.under(root, Duration.ofMinutes(1)), SiteOperationObserver.NONE)) {
            intervene(site);
            site.step();
            site.step();
        }

        List<Path> units;
        try (var walk = Files.walk(root)) {
            units = walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".csv.gz"))
                    .sorted().toList();
        }
        assertFalse(units.isEmpty(), "the archive writes gzipped CSV units");
        for (Path unit : units) {
            byte[] header = new byte[2];
            try (var input = Files.newInputStream(unit)) {
                assertEquals(2, input.read(header), unit.toString());
            }
            assertEquals((byte) 0x1f, header[0], unit + ": gzip magic");
            assertEquals((byte) 0x8b, header[1], unit + ": gzip magic");
        }
        try (var walk = Files.walk(root)) {
            assertTrue(walk.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
                    "and leaves no temporary file behind");
        }
    }

    @Test
    void shouldWriteTheSameArchiveShapeWithAnotherDuration(@TempDir Path directory) {
        Duration step = Duration.ofMinutes(1);
        Path root = directory.resolve("archive");
        String runId;
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), step,
                RoomSeedPolicy.of(SEED), new SiteHistoryPolicy(1, 1),
                SiteArchivePolicy.under(root, Duration.ofMinutes(2)), SiteOperationObserver.NONE)) {
            runId = site.history().identity().runId();
            intervene(site);
            for (int tick = 1; tick <= 4; tick++) site.step();
        }

        SiteArchiveReader reader = new SiteArchiveReader(root);
        assertEquals(step, reader.readRunConfiguration(runId).timeStep());
        assertEquals(Duration.ofMinutes(2), reader.readRunConfiguration(runId).periodLength());
        assertEquals(List.of(0L, 1L), reader.periods(runId, ROOM_01),
                "two ticks per period at one minute a tick");
        assertEquals(4, reader.serverRows(runId, ROOM_01, SiteOperationMatrix.SERVER, 1L, 4L)
                .rows().size());
    }
}

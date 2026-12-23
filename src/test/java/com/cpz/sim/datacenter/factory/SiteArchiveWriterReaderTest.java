package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writing units to a real directory and reading them back.
 *
 * <h2>The query MS06a.1.1 was built around</h2>
 * <p>{@code ROOM-01/C01/R02} over ticks 55 to 65 must give <b>132</b> server rows: eleven ticks of
 * twelve occupied slots, split 72 + 60 across two hourly units because tick 60 closes hour 0 and
 * tick 61 opens hour 1. Eight columns hold a rack called {@code R02} and both rooms hold a column
 * called {@code C01}, so a query that filters by rack code alone returns 1 056 rows and one that
 * forgets the room returns 264. Both are tested as controls, and so is a column the room does not
 * have.
 *
 * @author CPZ
 */
class SiteArchiveWriterReaderTest {

    private static final Path MULTIROOM = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final long SEED = 20_261_222L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RackLocation C01_R02 = new RackLocation("C01", new RackCode("R02"));

    // The MS06a.1.1 reproduction

    @Test
    void answersTheRackQueryWithExactlyTheRowsOfThatRackOfThatRoom(@TempDir Path directory)
            throws IOException {
        Archive archive = Archive.of(directory, 65);

        SiteArchiveQueryResult answer = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                C01_R02, 55L, 65L);
        List<SiteArchiveRow> rows = answer.rows();

        assertEquals(132, rows.size(), "eleven ticks of twelve occupied slots");
        assertTrue(answer.complete(), answer.describeShortfall());
        assertEquals(11L, answer.coveredTickCount());
        // 72 of them came out of hour 0 and 60 out of hour 1.
        long inFirstHour = rows.stream().filter(row -> row.whole("tick_index") <= 60L).count();
        assertEquals(72L, inFirstHour);
        assertEquals(60L, rows.size() - inFirstHour);
        // Eleven ticks, twelve distinct servers each, no duplicates.
        Set<Long> ticks = new java.util.TreeSet<>();
        Set<String> keys = new java.util.LinkedHashSet<>();
        for (SiteArchiveRow row : rows) {
            ticks.add(row.whole("tick_index"));
            assertEquals("C01", row.text("column"));
            assertEquals("R02", row.text("rack_code"));
            assertTrue(keys.add(row.whole("tick_index") + "/" + row.text("slot")),
                    "a row repeats");
        }
        assertEquals(11, ticks.size());
        assertEquals(List.of(55L, 56L, 57L, 58L, 59L, 60L, 61L, 62L, 63L, 64L, 65L),
                List.copyOf(ticks));
        assertEquals(132, keys.size());
    }

    @Test
    void keepsTheControlsOutOfThatAnswer(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 65);

        List<SiteArchiveRow> rows = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                C01_R02, 55L, 65L).rows();
        List<SiteArchiveRow> otherColumn = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                new RackLocation("C02", new RackCode("R02")), 55L, 65L).rows();
        List<SiteArchiveRow> otherRoom = archive.reader.serverRowsInRack(archive.runId, ROOM_02,
                C01_R02, 55L, 65L).rows();
        SiteArchiveQueryResult ghost = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                new RackLocation("C99", new RackCode("R02")), 55L, 65L);
        List<SiteArchiveRow> ghostColumn = ghost.rows();

        assertEquals(132, otherColumn.size());
        assertEquals(132, otherRoom.size());
        // A column the room does not declare is a negative control: it must find nothing at all.
        assertEquals(0, ghostColumn.size());
        // And finding nothing is not the same as not having looked: the interval was covered.
        assertTrue(ghost.complete(), ghost.describeShortfall());
        // The three answers are disjoint: no row of one appears in another.
        assertTrue(java.util.Collections.disjoint(rows, otherColumn));
        assertTrue(java.util.Collections.disjoint(rows, otherRoom));
        // Filtering by rack code alone would have returned every column's R02.
        assertEquals(8 * 132, countRowsWithRackCode(archive, "R02", 55L, 65L));
    }

    @Test
    void answersEachBoundaryTickOnItsOwn(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 65);

        for (long tick : List.of(55L, 60L, 61L, 65L)) {
            List<SiteArchiveRow> rows = archive.reader.serverRowsInRack(archive.runId, ROOM_01,
                    C01_R02, tick, tick).rows();
            assertEquals(12, rows.size(), "tick " + tick);
            for (SiteArchiveRow row : rows) assertEquals(tick, row.whole("tick_index"));
        }
        // Ticks 60 and 61 live in different units, which is the arithmetic that hides the bug.
        assertEquals(0L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(60), HOUR));
        assertEquals(1L, SiteArchivePeriod.indexOf(MINUTE.multipliedBy(61), HOUR));
        assertEquals(List.of(0L, 1L), archive.reader.periods(archive.runId, ROOM_01));
    }

    @Test
    void agreesFieldByFieldWithTheModelItWasWrittenFrom(@TempDir Path directory)
            throws IOException {
        Archive archive = Archive.of(directory, 65);
        ServerLocation location = new ServerLocation("C01", new RackCode("R02"), "S07");

        List<SiteArchiveRow> rows = archive.reader.serverRows(archive.runId, ROOM_01, location,
                55L, 65L).rows();

        assertEquals(11, rows.size());
        for (SiteArchiveRow row : rows) {
            long tick = row.whole("tick_index");
            DatacenterSimulationStepSnapshot step = archive.captures.get(tick).get(ROOM_01);
            ServerEnergySnapshot energy = find(step.energySnapshot().servers(), location);
            ServerTemperatureSnapshot temperature = find(step.temperatureSnapshot().servers(),
                    location);
            ServerHealthSnapshot health = find(step.healthSnapshot().servers(), location);
            String where = "tick " + tick;
            assertEquals(energy.serverCode(), row.text("server_code"), where);
            assertEquals(health.status().name(), row.text("status"), where);
            assertEquals(energy.utilization(), row.number("utilization"), where);
            assertEquals(energy.idlePowerWatts(), row.number("idle_power_watts"), where);
            assertEquals(energy.maxPowerWatts(), row.number("max_power_watts"), where);
            assertEquals(energy.currentPowerWatts(), row.number("current_power_watts"), where);
            assertEquals(temperature.currentPowerWatts(),
                    row.number("temperature_current_power_watts"), where);
            assertEquals(temperature.temperatureCelsius(), row.number("temperature_celsius"), where);
            assertEquals(health.thermalAlertLevel().name(), row.text("thermal_alert_level"), where);
            assertEquals(health.thermalProtectionState().name(),
                    row.text("thermal_protection_state"), where);
            assertEquals(health.alertReasons().size(), row.list("alert_reasons").size(), where);
            assertEquals(step.operationalSnapshot().elapsedSeconds(),
                    row.number("elapsed_seconds"), where);
        }
    }

    @Test
    void keepsAnEmptyAlertListAnEmptyListAndNotAnAbsence(@TempDir Path directory)
            throws IOException {
        Archive archive = Archive.of(directory, 2);

        SiteArchiveUnit unit = archive.reader.read(archive.runId, ROOM_01, 0L);
        List<SiteArchiveRow> servers = unit.rowsOf(SiteArchiveSchema.Section.SERVER_TICK);

        assertFalse(servers.isEmpty());
        boolean sawAnEmptyOne = false;
        for (SiteArchiveRow row : servers) {
            List<String> reasons = row.list("alert_reasons");
            if (reasons.isEmpty()) {
                sawAnEmptyOne = true;
                // The field really is empty, and the schema is what says that means "no alerts"
                // rather than "unknown".
                assertEquals("", row.field("alert_reasons"));
            }
        }
        assertTrue(sawAnEmptyOne, "no server without alerts in the fixture");
    }

    // Round trip against the real scenario, every section

    @Test
    void writesAndReadsBackEverySectionOfARealRun(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds);
        Map<Long, DatacenterSiteSnapshot> published = new LinkedHashMap<>();
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(directory, Duration.ofMinutes(2)))) {
            for (int tick = 0; tick < 5; tick++) {
                coordinator.step();
                DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
                published.put(snapshot.tick().index(), snapshot);
                writer.offer(snapshot);
            }
        }
        SiteArchiveReader reader = new SiteArchiveReader(directory);

        assertEquals(List.of("run-real"), reader.runs());
        assertEquals(List.of(ROOM_01, ROOM_02), reader.rooms("run-real"));
        assertEquals(List.of(0L, 1L, 2L), reader.periods("run-real", ROOM_01));
        SiteArchiveUnit unit = reader.read("run-real", ROOM_01, 0L);
        assertEquals("run-real", unit.runId());
        assertEquals(ROOM_01, unit.room());
        assertEquals(seeds.seedFor(ROOM_01), unit.roomSeed());
        assertEquals(MINUTE, unit.timeStep());
        assertEquals(Duration.ofMinutes(2), unit.periodLength());
        assertEquals(List.of("ROOM-01", "ROOM-02"), unit.declaredRooms());
        assertEquals(List.of("HA01", "HA02", "HA03", "HA04", "HA05"), unit.declaredAisles());
        assertEquals(1L, unit.firstTickIndex());
        assertEquals(2L, unit.lastTickIndex());
        assertEquals(2, unit.tickCount());
        assertTrue(unit.complete());
        assertEquals(Duration.ZERO, unit.periodStart());
        assertEquals(Duration.ofMinutes(2), unit.periodEnd());
        for (SiteArchiveSchema.Section section : List.of(
                SiteArchiveSchema.Section.ROOM_TICK, SiteArchiveSchema.Section.RACK_TICK,
                SiteArchiveSchema.Section.SERVER_TICK,
                SiteArchiveSchema.Section.COOLING_UNIT_TICK,
                SiteArchiveSchema.Section.COOLING_ZONE_TICK))
            assertFalse(unit.rowsOf(section).isEmpty(), section.sectionName() + " is empty");
        // Room and rack cooling units are both there, told apart by kind.
        Set<String> kinds = new java.util.TreeSet<>();
        unit.rowsOf(SiteArchiveSchema.Section.COOLING_UNIT_TICK)
                .forEach(row -> kinds.add(row.text("kind")));
        assertEquals(Set.of("RACK", "ROOM"), kinds);
    }

    @Test
    void keepsTheExactTimeTheEnergiesAndTheCoupledLedgerOfTheRoom(@TempDir Path directory)
            throws IOException {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(MULTIROOM);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds);
        Map<Long, DatacenterSiteSnapshot> published = new LinkedHashMap<>();
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(directory, HOUR))) {
            for (int tick = 0; tick < 3; tick++) {
                coordinator.step();
                DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
                published.put(snapshot.tick().index(), snapshot);
                writer.offer(snapshot);
            }
        }

        SiteArchiveUnit unit = new SiteArchiveReader(directory).read("run-real", ROOM_01, 0L);

        for (SiteArchiveRow row : unit.rowsOf(SiteArchiveSchema.Section.ROOM_TICK)) {
            long tick = row.whole("tick_index");
            DatacenterSiteSnapshot snapshot = published.get(tick);
            DatacenterSimulationStepSnapshot step = snapshot.findRoom(ROOM_01).orElseThrow();
            var operational = step.operationalSnapshot();
            assertEquals(snapshot.tick().elapsedTime().toNanos(), row.whole("elapsed_nanos"));
            assertEquals(operational.elapsedSeconds(), row.number("elapsed_seconds"));
            assertEquals(step.energySnapshot().consumedEnergyWh(), row.number("consumed_energy_wh"));
            assertTrue(row.flag("facility_present"));
            var ledger = operational.facilityEnergySnapshot().orElseThrow();
            assertEquals(ledger.consumedItEnergyWh(), row.number("consumed_it_energy_wh"));
            assertEquals(ledger.consumedRoomCoolingEnergyWh(),
                    row.number("consumed_room_cooling_energy_wh"));
            assertEquals(ledger.consumedRackCoolingEnergyWh(),
                    row.number("consumed_rack_cooling_energy_wh"));
            assertEquals(ledger.energyPue(), row.number("energy_pue"));
            assertTrue(row.flag("coupled_present"));
            var coupled = step.coupledThermalSnapshot().orElseThrow();
            assertEquals(coupled.removedHeatJoules(), row.number("removed_heat_joules"));
            assertEquals(coupled.energyBalanceResidualJoules(),
                    row.number("energy_balance_residual_joules"));
            assertTrue(row.flag("capacity_present"));
            assertEquals(operational.globalCoolingCapacityUtilization().orElseThrow(),
                    row.number("cooling_capacity_utilization"));
            assertTrue(row.flag("hottest_rack_present"));
            assertEquals(operational.hottestRackLocation().orElseThrow().column(),
                    row.optionalText("hottest_rack_column").orElseThrow());
            // The two IT accumulators stay apart in the file as well.
            assertNotEquals(0.0, row.number("consumed_energy_wh"));
        }
        // Every rack of the room is there, every tick.
        int racks = published.get(1L).findRoom(ROOM_01).orElseThrow().operationalSnapshot()
                .racks().size();
        assertEquals(racks * 3, unit.rowsOf(SiteArchiveSchema.Section.RACK_TICK).size());
        for (SiteArchiveRow row : unit.rowsOf(SiteArchiveSchema.Section.RACK_TICK)) {
            RackLocation location = new RackLocation(row.text("column"),
                    new RackCode(row.text("rack_code")));
            RackOperationalSnapshot rack = published.get(row.whole("tick_index"))
                    .findRoom(ROOM_01).orElseThrow().operationalSnapshot()
                    .findRack(location).orElseThrow();
            assertEquals(rack.currentPowerWatts(), row.number("current_power_watts"));
            assertEquals(rack.averageOnlineTemperatureCelsius(),
                    row.number("average_online_temperature_celsius"));
            assertEquals(rack.representativeTemperatureCelsius(),
                    row.number("representative_temperature_celsius"));
        }
    }

    // Periods, steps and gaps

    @Test
    void placesTheTicksOfAStepThatIsNotAMinute(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Duration step = Duration.ofSeconds(90);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, step, "run-90s");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step, seeds,
                new SiteHistoryPolicy(0, 1));
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(root, HOUR))) {
            for (int tick = 0; tick < 42; tick++) {
                coordinator.step();
                writer.offer(coordinator.lastSnapshot().orElseThrow());
            }
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);

        // 40 ticks of 90 s make exactly one hour, so period 0 holds ticks 1 to 40.
        SiteArchiveUnit first = reader.read("run-90s", ROOM_01, 0L);
        assertEquals(1L, first.firstTickIndex());
        assertEquals(40L, first.lastTickIndex());
        assertEquals(40, first.tickCount());
        assertTrue(first.complete());
        SiteArchiveUnit second = reader.read("run-90s", ROOM_01, 1L);
        assertEquals(41L, second.firstTickIndex());
        assertEquals(42L, second.lastTickIndex());
        assertFalse(second.complete(), "the last period was closed early");
        assertEquals(step, first.timeStep());
    }

    @Test
    void inventsNoSampleForAPeriodAStepJumpedOver(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        Duration step = Duration.ofHours(2);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, step, "run-jump");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, step, seeds,
                new SiteHistoryPolicy(0, 1));
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(root, HOUR))) {
            for (int tick = 0; tick < 2; tick++) {
                coordinator.step();
                writer.offer(coordinator.lastSnapshot().orElseThrow());
            }
        }
        SiteArchiveReader reader = new SiteArchiveReader(root);

        // Two ticks, two hours apart: they land in periods 1 and 3, and nothing is written for 0
        // and 2, because nothing happened in them.
        assertEquals(List.of(1L, 3L), reader.periods("run-jump", ROOM_01));
        SiteArchiveInspection inspection = reader.inspect("run-jump",
                List.of(ROOM_01, ROOM_02), 0L, 3L);
        assertEquals(List.of(0L, 2L), inspection.missingByRoom().get(ROOM_01));
        assertEquals(List.of(1L, 3L), inspection.completeSitePeriods());
        assertFalse(inspection.isClean());
    }

    @Test
    void declaresASitePeriodCompleteOnlyOnceEveryRoomHasPublishedIt(@TempDir Path directory)
            throws IOException {
        Archive archive = Archive.of(directory, 65);

        SiteArchiveInspection all = archive.reader.inspect(archive.runId,
                List.of(ROOM_01, ROOM_02), 0L, 1L);
        assertEquals(List.of(0L, 1L), all.completeSitePeriods());

        // Take one room's unit away and the site period stops being complete, while the other
        // room's own unit is untouched.
        Files.delete(SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_02, 1L));
        SiteArchiveInspection missing = archive.reader.inspect(archive.runId,
                List.of(ROOM_01, ROOM_02), 0L, 1L);
        assertEquals(List.of(0L), missing.completeSitePeriods());
        assertEquals(List.of(1L), missing.missingByRoom().get(ROOM_02));
        assertEquals(List.of(), missing.missingByRoom().get(ROOM_01));
        assertEquals(List.of(0L, 1L), missing.periodsByRoom().get(ROOM_01));
    }

    // Retry, partial close, interruption and corruption

    @Test
    void writesTheSamePeriodTwiceWithoutWritingItTwice(@TempDir Path directory) throws IOException {
        Archive first = Archive.of(directory.resolve("one"), 61);
        Path source = SiteArchiveLayout.unitFile(first.root, first.runId, ROOM_01, 0L);
        byte[] before = Files.readAllBytes(source);

        // The same run, the same seeds, the same ticks: the retry finds its own unit already there.
        Archive retry = Archive.reusing(first, directory.resolve("one"), 61);

        SiteArchivePublication publication = retry.publications.stream()
                .filter(one -> one.room().equals(ROOM_01) && one.periodIndex() == 0L)
                .findFirst().orElseThrow();
        assertTrue(publication.alreadyPresent());
        assertArrayEqualsQuietly(before, Files.readAllBytes(source));
    }

    @Test
    void refusesToPutTwoDifferentContentsUnderOneNameAndKeepsTheFirst(@TempDir Path directory)
            throws IOException {
        Archive first = Archive.of(directory.resolve("one"), 61);
        Path target = SiteArchiveLayout.unitFile(first.root, first.runId, ROOM_01, 0L);
        byte[] before = Files.readAllBytes(target);
        Path configurationPath = SiteArchiveLayout.runDirectory(first.root, first.runId)
                .resolve(SiteRunConfiguration.FILE_NAME);
        byte[] configuration = Files.readAllBytes(configurationPath);

        // The same run id over a different seed produces different numbers for the same ticks.
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario2"));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, first.runId);
        RoomSeedPolicy otherSeeds = RoomSeedPolicy.of(SEED + 1L);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                otherSeeds, new SiteHistoryPolicy(0, 1));
        SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, otherSeeds,
                SiteArchivePolicy.under(first.root, HOUR));
        SiteArchiveException refused = assertThrows(SiteArchiveException.class, () -> {
            for (int tick = 0; tick < 61; tick++) {
                coordinator.step();
                writer.offer(coordinator.lastSnapshot().orElseThrow());
            }
        });

        // The clash is caught at the run configuration, which goes down before the first unit of
        // a run: two runs that were set up differently cannot share one name, and that is known
        // before a single tick is written.
        assertTrue(refused.getMessage().contains("different run configuration is already at"),
                refused.getMessage());
        assertTrue(refused.durablePath().orElseThrow().endsWith("run-configuration.json"));
        assertArrayEqualsQuietly(before, Files.readAllBytes(target));
        assertArrayEqualsQuietly(configuration, Files.readAllBytes(configurationPath));
    }

    @Test
    void refusesADifferentUnitUnderANameThatIsAlreadyTakenAndKeepsTheFirst(@TempDir Path directory)
            throws IOException {
        Archive first = Archive.of(directory.resolve("one"), 61);
        Archive other = Archive.of(directory.resolve("two"), 61, SEED + 1L);
        Path target = SiteArchiveLayout.unitFile(first.root, first.runId, ROOM_01, 0L);

        // Somebody put a different, perfectly valid unit under the name this run uses. Re-offering
        // the original ticks must not overwrite it.
        Files.copy(SiteArchiveLayout.unitFile(other.root, other.runId, ROOM_01, 0L), target,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        byte[] before = Files.readAllBytes(target);
        SiteArchiveException refused = assertThrows(SiteArchiveException.class,
                () -> Archive.build(first.site, first.root, first.runId, 61, SEED));

        assertTrue(refused.getMessage().contains("different unit is already at"),
                refused.getMessage());
        assertTrue(refused.durablePath().orElseThrow().contains("period-000000"));
        assertArrayEqualsQuietly(before, Files.readAllBytes(target));
    }

    @Test
    void publishesWhatIsOpenWhenItIsClosedEarly(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 5);

        SiteArchiveUnit unit = archive.reader.read(archive.runId, ROOM_01, 0L);

        assertEquals(5, unit.tickCount());
        assertFalse(unit.complete(), "five ticks are not a whole hour");
        assertEquals(1L, unit.firstTickIndex());
        assertEquals(5L, unit.lastTickIndex());
        assertEquals(5 * SiteArchiveScenario.serversPerRoom(),
                unit.rowsOf(SiteArchiveSchema.Section.SERVER_TICK).size());
    }

    @Test
    void leavesNothingHalfPublishedWhenAWriteIsInterrupted(@TempDir Path directory)
            throws IOException {
        Archive archive = Archive.of(directory, 61);
        Path target = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 0L);
        Path leftover = SiteArchiveLayout.temporaryFile(archive.root, archive.runId, ROOM_01, 9L);

        // What an interrupted write leaves behind is a temporary file, never a half unit.
        Files.write(leftover, "#cpz-sim-datacenter-archive 1\n#section run 1\n"
                .getBytes(StandardCharsets.UTF_8));
        SiteArchiveInspection inspection = archive.reader.inspect(archive.runId,
                List.of(ROOM_01, ROOM_02), 0L, 1L);

        assertEquals(List.of(leftover), inspection.leftovers());
        assertEquals(List.of(), inspection.defects());
        assertFalse(inspection.isClean());
        // The leftover is reported and left exactly where it is: nothing is purged.
        assertTrue(Files.exists(leftover));
        assertTrue(Files.exists(target));
        assertEquals(List.of(0L, 1L), archive.reader.periods(archive.runId, ROOM_01));
    }

    @Test
    void refusesATruncatedUnitAndSaysSo(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 61);
        Path target = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 0L);
        byte[] whole = Files.readAllBytes(target);
        Files.write(target, java.util.Arrays.copyOf(whole, whole.length / 2));

        SiteArchiveException refused = assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));

        assertTrue(refused.getMessage().contains("period-000000"));
        SiteArchiveInspection inspection = archive.reader.inspect(archive.runId,
                List.of(ROOM_01, ROOM_02), 0L, 1L);
        assertEquals(1, inspection.defects().size());
        assertEquals(target, inspection.defects().get(0).path());
        // The other room and the other period are untouched and still readable.
        assertEquals(61L, archive.reader.read(archive.runId, ROOM_01, 1L).lastTickIndex());
        assertEquals(60L, archive.reader.read(archive.runId, ROOM_02, 0L).lastTickIndex());
    }

    @Test
    void refusesAFileThatIsNotAUnitOfThisArchive(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 5);
        Path target = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 0L);

        gzipTo(target, "hello, this is not a unit\n");
        assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));

        gzipTo(target, "#cpz-sim-datacenter-archive 99\n#end\n");
        SiteArchiveException version = assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));
        assertTrue(version.getMessage().contains("version 99"));

        Files.write(target, "not gzip at all".getBytes(StandardCharsets.UTF_8));
        assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));

        Files.delete(target);
        assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));
    }

    @Test
    void refusesAUnitWhoseHeaderAndRowsDisagree(@TempDir Path directory) throws IOException {
        Archive archive = Archive.of(directory, 3);
        Path target = SiteArchiveLayout.unitFile(archive.root, archive.runId, ROOM_01, 0L);
        String text = gunzip(target);

        gzipTo(target, text.replace("#section room_tick 3", "#section room_tick 4"));
        SiteArchiveException shortCount = assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));
        // A count that is too high walks into the next section line, which is not a row.
        assertTrue(shortCount.getMessage().contains("room_tick"), shortCount.getMessage());

        // Now the other way round: the meta row claims more room rows than the section carries.
        gzipTo(target, withMetaField(text, "room_tick_rows", "9"));
        SiteArchiveException wrongCount = assertThrows(SiteArchiveException.class,
                () -> archive.reader.read(archive.runId, ROOM_01, 0L));
        assertTrue(wrongCount.getMessage().contains("declares 9"), wrongCount.getMessage());
    }

    @Test
    void writesNothingAnywhereWithTheArchiveOff(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-off");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        Path root = directory.resolve("archive");
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds,
                new SiteHistoryPolicy(0, 1));
        try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.disabled())) {
            assertFalse(writer.enabled());
            assertTrue(writer.runDirectory().isEmpty());
            for (int tick = 0; tick < 3; tick++) {
                coordinator.step();
                assertTrue(writer.offer(coordinator.lastSnapshot().orElseThrow()).isEmpty());
            }
        }

        assertFalse(Files.exists(root));
        try (var entries = Files.list(directory)) {
            assertEquals(List.of("scenario"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void refusesATickThatGoesBackAndAnOfferAfterClose(@TempDir Path directory) throws IOException {
        DatacenterSiteDefinition site = SiteArchiveScenario.write(directory.resolve("scenario"));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-order");
        RoomSeedPolicy seeds = RoomSeedPolicy.of(SEED);
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE, seeds,
                new SiteHistoryPolicy(2, 2));
        SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                SiteArchivePolicy.under(directory.resolve("archive"), HOUR));
        coordinator.step();
        DatacenterSiteSnapshot first = coordinator.lastSnapshot().orElseThrow();
        coordinator.step();
        writer.offer(coordinator.lastSnapshot().orElseThrow());

        assertThrows(IllegalArgumentException.class, () -> writer.offer(first));
        writer.closeAndFlush();
        assertTrue(writer.closeAndFlush().isEmpty(), "closing twice does nothing twice");
        assertThrows(IllegalStateException.class, () -> writer.offer(first));
    }

    // Helpers

    private static <T> T find(List<T> servers, ServerLocation location) {
        for (T server : servers) {
            ServerLocation at = server instanceof ServerEnergySnapshot energy ? energy.location()
                    : server instanceof ServerTemperatureSnapshot temperature
                            ? temperature.location()
                            : ((ServerHealthSnapshot) server).location();
            if (location.equals(at)) return server;
        }
        throw new IllegalStateException("no " + location.code() + " in the capture");
    }

    private static long countRowsWithRackCode(Archive archive, String rackCode, long first,
            long last) {
        long found = 0L;
        for (long period : archive.reader.periods(archive.runId, ROOM_01)) {
            SiteArchiveUnit unit = archive.reader.read(archive.runId, ROOM_01, period);
            for (SiteArchiveRow row : unit.rowsOf(SiteArchiveSchema.Section.SERVER_TICK)) {
                long tick = row.whole("tick_index");
                if (tick < first || tick > last) continue;
                if (rackCode.equals(row.text("rack_code"))) found++;
            }
        }
        return found;
    }

    private static void assertArrayEqualsQuietly(byte[] expected, byte[] found) {
        assertEquals(expected.length, found.length, "the file changed size");
        assertTrue(java.util.Arrays.equals(expected, found), "the file changed content");
    }

    /** Rewrites one field of the single meta row, leaving the rest of the unit as it was. */
    private static String withMetaField(String text, String column, String value) {
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        int header = lines.indexOf("#section meta 1");
        assertTrue(header >= 0, "the unit has no meta section");
        List<String> names = SiteArchiveText.fields(lines.get(header + 1));
        int index = names.indexOf(column);
        assertTrue(index >= 0, "the meta section has no column " + column);
        List<String> fields = new ArrayList<>(SiteArchiveText.fields(lines.get(header + 2)));
        fields.set(index, value);
        lines.set(header + 2, SiteArchiveText.line(fields));
        return String.join("\n", lines);
    }

    private static void gzipTo(Path path, String text) throws IOException {
        try (OutputStream file = Files.newOutputStream(path, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
                var gzip = new java.util.zip.GZIPOutputStream(file)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String gunzip(Path path) throws IOException {
        try (var file = Files.newInputStream(path);
                var gzip = new java.util.zip.GZIPInputStream(file)) {
            return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A written archive of the isolated fixture, with the captures it was written from. */
    private record Archive(DatacenterSiteDefinition site, Path root, String runId,
            SiteArchiveReader reader,
            Map<Long, Map<RoomCode, DatacenterSimulationStepSnapshot>> captures,
            List<SiteArchivePublication> publications) {

        private static Archive of(Path directory, int ticks) {
            return of(directory, ticks, SEED);
        }

        private static Archive of(Path directory, int ticks, long seed) {
            return build(SiteArchiveScenario.write(directory.resolve("scenario")),
                    directory.resolve("archive"), "run-archive", ticks, seed);
        }

        private static Archive reusing(Archive first, Path directory, int ticks) {
            return build(SiteArchiveScenario.write(directory.resolve("scenario")), first.root,
                    first.runId, ticks, SEED);
        }

        private static Archive build(DatacenterSiteDefinition site, Path root, String runId,
                int ticks, long seed) {
            SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, runId);
            RoomSeedPolicy seeds = RoomSeedPolicy.of(seed);
            DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site, MINUTE,
                    seeds, new SiteHistoryPolicy(0, 1));
            Map<Long, Map<RoomCode, DatacenterSimulationStepSnapshot>> captures =
                    new LinkedHashMap<>();
            List<SiteArchivePublication> publications = new ArrayList<>();
            try (SiteArchiveWriter writer = new SiteArchiveWriter(site, identity, seeds,
                    SiteArchivePolicy.under(root, HOUR))) {
                for (int tick = 0; tick < ticks; tick++) {
                    coordinator.step();
                    DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();
                    captures.put(snapshot.tick().index(), snapshot.rooms());
                    publications.addAll(writer.offer(snapshot).published());
                }
                publications.addAll(writer.closeAndFlush().published());
            }
            return new Archive(site, root, runId, new SiteArchiveReader(root), captures,
                    publications);
        }
    }

}

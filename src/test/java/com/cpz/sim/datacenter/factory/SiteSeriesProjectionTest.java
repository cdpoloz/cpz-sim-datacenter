package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One publication of the coordinator, read as one point of the series.
 *
 * <h2>Two ways of being right</h2>
 * <p>Every test that follows checks the site row twice. Once against
 * {@code DatacenterSiteSnapshot.operational()}, bit for bit, because the row must be that
 * publication and not a second opinion about it. And once against arithmetic the test states
 * itself from figures it chose, because agreeing with the aggregate would prove nothing if the
 * aggregate were wrong. The numbers are picked so that every sum and every quotient is exact in
 * binary and the two checks can both be exact.
 *
 * @author CPZ
 */
class SiteSeriesProjectionTest {

    private static final Duration MINUTE = SiteAggregateFixtures.MINUTE;
    private static final RoomCode ROOM_01 = SiteAggregateFixtures.ROOM_01;
    private static final RoomCode ROOM_02 = SiteAggregateFixtures.ROOM_02;
    private static final RoomCode ROOM_03 = SiteAggregateFixtures.ROOM_03;
    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");

    // Two unequal rooms, every figure present

    @Test
    void copiesTheSitePublicationAndAgreesWithItsOwnArithmetic() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, roomCooledOnly(), ROOM_02, roomAndRackCooled()));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, snapshot);
        SiteOperationalRow row = point.site();

        assertSameAsPublication(row, snapshot.operational());

        // ... and the arithmetic, stated here and nowhere else.
        assertEquals(300.0, row.idleItPowerWatts());
        assertEquals(3_000.0, row.maxItPowerWatts());
        assertEquals(1_000.0, row.currentItPowerWatts());
        assertEquals(400.0, row.coolingPowerWatts());
        assertEquals(1_400.0, row.totalFacilityPowerWatts());
        assertEquals(1.4, row.pue());
        assertEquals(100.0, row.consumedItEnergyWh());
        assertEquals(60.0, row.consumedCoolingEnergyWh());
        assertEquals(160.0, row.consumedFacilityEnergyWh());
        assertEquals(1.6, row.energyPue());
        assertEquals(30L, row.installedServerCount());
        assertEquals(20L, row.onlineServerCount());
        assertEquals(10L, row.offlineServerCount());
        // (30 C x 8) + (36 C x 12), over 20 online servers.
        assertEquals(33.6, row.averageOnlineServerTemperatureCelsius());
        // (0.5 x 8) + (0.75 x 12), over the same 20.
        assertEquals(0.65, row.totalItUtilization());
        assertEquals(105_000.0, row.usedCoolingCapacityWatts());
        assertEquals(130_000.0, row.availableCoolingCapacityWatts());
        assertEquals(105_000.0 / 130_000.0, row.coolingCapacityUtilization());
        // The two PUEs answer different questions and here they disagree, as they should.
        assertNotEquals(row.pue(), row.energyPue());
    }

    @Test
    void carriesOneRowPerDeclaredRoomInDeclaredOrder() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, roomCooledOnly(), ROOM_02, roomAndRackCooled()));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, snapshot);

        assertEquals(2, point.rooms().size());
        assertEquals(List.of(ROOM_01, ROOM_02),
                point.rooms().stream().map(RoomOperationalRow::roomCode).toList());
        assertEquals(400.0, point.findRoom(ROOM_01).orElseThrow().currentItPowerWatts());
        assertEquals(600.0, point.findRoom(ROOM_02).orElseThrow().currentItPowerWatts());
        assertTrue(point.findRoom(ROOM_03).isEmpty());
        // Room figures are the room's own, never the site's share of them.
        assertEquals(20.0, point.findRoom(ROOM_01).orElseThrow().consumedCoolingEnergyWh());
        assertEquals(40.0, point.findRoom(ROOM_02).orElseThrow().consumedCoolingEnergyWh());
        assertEquals(0.0, point.findRoom(ROOM_01).orElseThrow().consumedRackCoolingEnergyWh());
        assertEquals(15.0, point.findRoom(ROOM_02).orElseThrow().consumedRackCoolingEnergyWh());
    }

    @Test
    void keepsTheExactTickOfTheRunWithoutStoringIt() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01);
        Duration step = Duration.ofMillis(1_500);
        SimulationTick tick = new SimulationTick(7L, step.multipliedBy(7L), step);
        DatacenterSimulationStepSnapshot capture = SiteAggregateFixtures.room()
                .tick(7L, 10.5)
                .itPower(100.0, 500.0, 300.0)
                .itEnergy(5.0)
                .servers(4, 4, 30.0, 0.5)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, step, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity,
                DatacenterSiteSnapshot.of(site, tick, SiteAggregateFixtures.site(ROOM_01, capture)));

        assertEquals(Duration.ofMillis(10_500), point.elapsedTime());
        assertEquals(tick, point.tick());
        assertEquals(10.5, point.site().elapsedSeconds());
        assertEquals("run-A", point.runId());
    }

    // Absence, zero and the shapes in between

    @Test
    void losesTheSiteCoolingEnergyWhenOneRoomHasNoLedgerAndKeepsTheRest() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSimulationStepSnapshot withLedger = SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .coolingPower(100.0)
                .itEnergy(40.0)
                .coolingEnergy(20.0, 0.0)
                .roomCoolingCapacity(100.0, 30_000.0, 40_000.0, 50_000.0)
                .servers(10, 8, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot withoutLedger = SiteAggregateFixtures.room()
                .itPower(200.0, 2_000.0, 600.0)
                .coolingPower(300.0)
                .itEnergy(60.0)
                .roomCoolingCapacity(300.0, 50_000.0, 60_000.0, 70_000.0)
                .servers(20, 12, 36.0, 0.75)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, withLedger, ROOM_02, withoutLedger)));
        SiteOperationalRow row = point.site();

        assertSameAsPublication(row, point(site, identity, withLedger, withoutLedger).operational());
        // The power is known for both rooms, so the site still has it.
        assertEquals(400.0, row.coolingPowerWatts());
        assertEquals(1.4, row.pue());
        assertTrue(row.hasCoolingPower());
        // The energy is not, so the site has none of it and no energy PUE either.
        assertTrue(Double.isNaN(row.consumedCoolingEnergyWh()));
        assertTrue(Double.isNaN(row.consumedFacilityEnergyWh()));
        assertTrue(Double.isNaN(row.energyPue()));
        assertFalse(row.hasCoolingEnergy());
        assertEquals(100.0, row.consumedItEnergyWh());
        // The room that did report keeps its own figure untouched.
        assertEquals(20.0, point.findRoom(ROOM_01).orElseThrow().consumedCoolingEnergyWh());
        assertTrue(Double.isNaN(point.findRoom(ROOM_02).orElseThrow().consumedCoolingEnergyWh()));
    }

    @Test
    void losesTheSiteCapacityWhenOneRoomCapturedNoCooling() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSimulationStepSnapshot withCapacity = SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .itEnergy(40.0)
                .roomCoolingCapacity(0.0, 30_000.0, 40_000.0, 50_000.0)
                .coolingPower(0.0)
                .servers(10, 8, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot bare = SiteAggregateFixtures.room()
                .itPower(200.0, 2_000.0, 600.0)
                .itEnergy(60.0)
                .servers(20, 12, 36.0, 0.75)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, withCapacity, ROOM_02, bare)));
        SiteOperationalRow row = point.site();

        assertFalse(row.hasCoolingCapacity());
        assertTrue(Double.isNaN(row.usedCoolingCapacityWatts()));
        assertTrue(Double.isNaN(row.availableCoolingCapacityWatts()));
        assertTrue(Double.isNaN(row.coolingCapacityUtilization()));
        // Absence at the site does not reach down into the room that did capture.
        assertEquals(30_000.0, point.findRoom(ROOM_01).orElseThrow().usedCoolingCapacityWatts());
        assertFalse(point.findRoom(ROOM_02).orElseThrow().hasCoolingCapacity());
        assertEquals(0.75, point.findRoom(ROOM_01).orElseThrow().coolingCapacityUtilization());
    }

    @Test
    void reportsZeroUtilizationWhenNoRoomHasCapacityToOffer() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSimulationStepSnapshot first = SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .itEnergy(40.0)
                .coolingPower(0.0)
                .roomCoolingCapacity(0.0, 0.0, 0.0, 0.0)
                .servers(10, 8, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot second = SiteAggregateFixtures.room()
                .itPower(200.0, 2_000.0, 600.0)
                .itEnergy(60.0)
                .coolingPower(0.0)
                .roomCoolingCapacity(0.0, 0.0, 0.0, 0.0)
                .servers(20, 12, 36.0, 0.75)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteOperationalRow row = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, first, ROOM_02, second))).site();

        assertTrue(row.hasCoolingCapacity());
        assertEquals(0.0, row.usedCoolingCapacityWatts());
        assertEquals(0.0, row.availableCoolingCapacityWatts());
        assertEquals(0.0, row.coolingCapacityUtilization());
        // Zero available capacity is information; it is not the same answer as no capture at all.
        assertEquals(0.0, row.coolingPowerWatts());
        assertEquals(1.0, row.pue());
    }

    @Test
    void reportsNoAverageWhenNobodyIsOnlineAnywhere() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSimulationStepSnapshot first = SiteAggregateFixtures.room()
                .itPower(0.0, 1_000.0, 0.0)
                .itEnergy(40.0)
                .ambient(21.0)
                .servers(10, 0, Double.NaN, Double.NaN)
                .build();
        DatacenterSimulationStepSnapshot second = SiteAggregateFixtures.room()
                .itPower(0.0, 2_000.0, 0.0)
                .itEnergy(60.0)
                .ambient(27.0)
                .servers(20, 0, Double.NaN, Double.NaN)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, first, ROOM_02, second)));
        SiteOperationalRow row = point.site();

        assertEquals(30L, row.installedServerCount());
        assertEquals(0L, row.onlineServerCount());
        assertEquals(30L, row.offlineServerCount());
        assertTrue(Double.isNaN(row.averageOnlineServerTemperatureCelsius()));
        assertTrue(Double.isNaN(row.totalItUtilization()));
        assertFalse(row.hasOnlineServers());
        // There is no site air to fall back on, and the rooms keep their own, which differ.
        assertEquals(21.0, point.findRoom(ROOM_01).orElseThrow().ambientTemperatureCelsius());
        assertEquals(27.0, point.findRoom(ROOM_02).orElseThrow().ambientTemperatureCelsius());
    }

    @Test
    void weighsTheAverageByOnlineServersAndNotByRooms() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        // One crowded warm room, one nearly empty cold one: the plain mean of the two room averages
        // would be 25 C, the online-weighted one is 29 C.
        DatacenterSimulationStepSnapshot crowded = SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .itEnergy(40.0)
                .servers(16, 15, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot empty = SiteAggregateFixtures.room()
                .itPower(200.0, 2_000.0, 600.0)
                .itEnergy(60.0)
                .servers(16, 1, 20.0, 0.25)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteOperationalRow row = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, crowded, ROOM_02, empty))).site();

        assertEquals(16L, row.onlineServerCount());
        assertEquals((30.0 * 15 + 20.0 * 1) / 16, row.averageOnlineServerTemperatureCelsius());
        assertNotEquals(25.0, row.averageOnlineServerTemperatureCelsius());
        assertEquals((0.5 * 15 + 0.25 * 1) / 16, row.totalItUtilization());
    }

    @Test
    void ignoresARoomWithNobodyOnlineWhenWeighingTheRest() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSimulationStepSnapshot busy = SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .itEnergy(40.0)
                .servers(8, 8, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot asleep = SiteAggregateFixtures.room()
                .itPower(0.0, 2_000.0, 0.0)
                .itEnergy(60.0)
                .ambient(45.0)
                .servers(20, 0, Double.NaN, Double.NaN)
                .build();
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        SiteOperationalRow row = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, busy, ROOM_02, asleep))).site();

        // The sleeping room's ambient reading of 45 C never reaches the site average.
        assertEquals(30.0, row.averageOnlineServerTemperatureCelsius());
        assertEquals(0.5, row.totalItUtilization());
        assertEquals(28L, row.installedServerCount());
        assertEquals(8L, row.onlineServerCount());
    }

    // Refusals

    @Test
    void refusesASnapshotOfAnotherRun() {
        DatacenterSiteDefinition two = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteDefinition one = SiteAggregateFixtures.siteDefinition(ROOM_01);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(two,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, roomCooledOnly(), ROOM_02, roomAndRackCooled()));

        IllegalArgumentException fewer = assertThrows(IllegalArgumentException.class,
                () -> SiteSeriesProjection.project(SiteSeriesIdentity.of(one, MINUTE, "run-A"),
                        snapshot));
        assertTrue(fewer.getMessage().contains("declares 1"));

        IllegalArgumentException step = assertThrows(IllegalArgumentException.class,
                () -> SiteSeriesProjection.project(
                        SiteSeriesIdentity.of(two, Duration.ofSeconds(30), "run-A"), snapshot));
        assertTrue(step.getMessage().contains("not the same run"));
    }

    @Test
    void refusesASnapshotWhoseRoomsComeInAnotherOrder() {
        DatacenterSiteDefinition declared = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteDefinition reversed = SiteAggregateFixtures.siteDefinition(ROOM_02, ROOM_01);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(reversed,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_02, roomAndRackCooled(), ROOM_01, roomCooledOnly()));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SiteSeriesProjection.project(SiteSeriesIdentity.of(declared, MINUTE, "run-A"),
                        snapshot));

        assertTrue(refused.getMessage().contains("declared order"));
    }

    @Test
    void refusesToAssembleAPointOutOfRowsThatDisagree() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        SiteSeriesPoint sound = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, roomCooledOnly(), ROOM_02, roomAndRackCooled())));
        RoomOperationalRow first = sound.rooms().get(0);
        RoomOperationalRow second = sound.rooms().get(1);

        // One room missing.
        assertThrows(IllegalArgumentException.class,
                () -> new SiteSeriesPoint(identity, 1L, sound.site(), List.of(first), List.of()));
        // The declared order broken.
        assertThrows(IllegalArgumentException.class,
                () -> new SiteSeriesPoint(identity, 1L, sound.site(), List.of(second, first), List.of()));
        // A room standing on another tick than the point.
        assertThrows(IllegalArgumentException.class,
                () -> new SiteSeriesPoint(identity, 2L, sound.site(), List.of(first, second), List.of()));
        // A room whose elapsed time does not follow from the step.
        RoomOperationalRow drifted = new RoomOperationalRow(ROOM_02, 1L, 61.0,
                0.0, 100.0, 50.0, Double.NaN, Double.NaN, Double.NaN, 1.0, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 4L, 4L, 30.0, 0.5, Double.NaN, Double.NaN, Double.NaN,
                24.0, Double.NaN);
        assertThrows(IllegalArgumentException.class,
                () -> new SiteSeriesPoint(identity, 1L, sound.site(), List.of(first, drifted), List.of()));
        // Nothing at all.
        assertThrows(NullPointerException.class,
                () -> new SiteSeriesPoint(identity, 1L, sound.site(), null, List.of()));
        assertThrows(NullPointerException.class, () -> SiteSeriesProjection.project(identity, null));
        assertThrows(NullPointerException.class, () -> SiteSeriesProjection.project(null, null));
    }

    @Test
    void doesNotFollowTheRowListItWasBuiltFrom() {
        DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        SiteSeriesPoint sound = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, roomCooledOnly())));
        List<RoomOperationalRow> rows = new ArrayList<>(sound.rooms());

        SiteSeriesPoint point = new SiteSeriesPoint(identity, 1L, sound.site(), rows, List.of());
        rows.clear();

        assertEquals(1, point.rooms().size());
        assertThrows(UnsupportedOperationException.class, () -> point.rooms().clear());
    }

    // A real run

    @Test
    void projectsARealTwoRoomRunAndStaysWithItsPublication() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(20_261_222L));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        coordinator.step();
        coordinator.step();
        coordinator.step();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        SiteSeriesPoint point = SiteSeriesProjection.project(identity, snapshot);

        assertSameAsPublication(point.site(), snapshot.operational());
        assertEquals(3L, point.tickIndex());
        assertEquals(Duration.ofMinutes(3), point.elapsedTime());
        assertEquals(180.0, point.site().elapsedSeconds());
        assertEquals(List.of(new RoomCode("ROOM-01"), new RoomCode("ROOM-02")),
                point.rooms().stream().map(RoomOperationalRow::roomCode).toList());
        // The site counts exactly what its rooms count, no more and no less.
        long installed = point.rooms().stream()
                .mapToLong(RoomOperationalRow::installedServerCount).sum();
        long online = point.rooms().stream().mapToLong(RoomOperationalRow::onlineServerCount).sum();
        assertEquals(installed, point.site().installedServerCount());
        assertEquals(online, point.site().onlineServerCount());
        assertTrue(point.site().hasCoolingPower() && point.site().hasCoolingEnergy()
                && point.site().hasCoolingCapacity());
    }

    // Helpers

    private static void assertSameAsPublication(SiteOperationalRow row,
            SiteOperationalSnapshot published) {
        SiteElectricalSnapshot electrical = published.electrical();
        SiteServerSnapshot servers = published.servers();
        SiteCoolingSnapshot cooling = published.cooling();
        assertEquals(electrical.idleItPowerWatts(), row.idleItPowerWatts());
        assertEquals(electrical.maxItPowerWatts(), row.maxItPowerWatts());
        assertEquals(electrical.currentItPowerWatts(), row.currentItPowerWatts());
        assertEquals(electrical.coolingPowerWatts(), row.coolingPowerWatts());
        assertEquals(electrical.totalFacilityPowerWatts(), row.totalFacilityPowerWatts());
        assertEquals(electrical.pue(), row.pue());
        assertEquals(electrical.consumedItEnergyWh(), row.consumedItEnergyWh());
        assertEquals(electrical.consumedCoolingEnergyWh(), row.consumedCoolingEnergyWh());
        assertEquals(electrical.consumedFacilityEnergyWh(), row.consumedFacilityEnergyWh());
        assertEquals(electrical.energyPue(), row.energyPue());
        assertEquals(servers.installedServerCount(), row.installedServerCount());
        assertEquals(servers.onlineServerCount(), row.onlineServerCount());
        assertEquals(servers.offlineServerCount(), row.offlineServerCount());
        assertEquals(servers.averageOnlineServerTemperatureCelsius(),
                row.averageOnlineServerTemperatureCelsius());
        assertEquals(servers.totalItUtilization(), row.totalItUtilization());
        assertEquals(cooling.hasCapacity(), row.hasCoolingCapacity());
        if (cooling.hasCapacity()) {
            assertEquals(cooling.usedCoolingCapacityWatts().orElseThrow(),
                    row.usedCoolingCapacityWatts());
            assertEquals(cooling.availableCoolingCapacityWatts().orElseThrow(),
                    row.availableCoolingCapacityWatts());
            assertEquals(cooling.coolingCapacityUtilization().orElseThrow(),
                    row.coolingCapacityUtilization());
        }
    }

    private static DatacenterSiteSnapshot point(DatacenterSiteDefinition site,
            SiteSeriesIdentity identity, DatacenterSimulationStepSnapshot first,
            DatacenterSimulationStepSnapshot second) {
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms =
                SiteAggregateFixtures.site(ROOM_01, first, ROOM_02, second);
        return DatacenterSiteSnapshot.of(site, SiteAggregateFixtures.minuteTick(1L), rooms);
    }

    /** 400 W of IT and 100 W of room cooling, 40 Wh and 20 Wh accumulated, 8 of 10 online at 30 C. */
    private static DatacenterSimulationStepSnapshot roomCooledOnly() {
        return SiteAggregateFixtures.room()
                .itPower(100.0, 1_000.0, 400.0)
                .coolingPower(100.0)
                .itEnergy(40.0)
                .coolingEnergy(20.0, 0.0)
                .roomCoolingCapacity(100.0, 30_000.0, 40_000.0, 50_000.0)
                .servers(10, 8, 30.0, 0.5)
                .build();
    }

    /** 600 W of IT, 200 W of room and 100 W of rack cooling, 12 of 20 online at 36 C. */
    private static DatacenterSimulationStepSnapshot roomAndRackCooled() {
        return SiteAggregateFixtures.room()
                .itPower(200.0, 2_000.0, 600.0)
                .coolingPower(300.0)
                .itEnergy(60.0)
                .coolingEnergy(25.0, 15.0)
                .roomCoolingCapacity(200.0, 50_000.0, 60_000.0, 70_000.0)
                .rackCoolingCapacity(100.0, 25_000.0, 30_000.0)
                .servers(20, 12, 36.0, 0.75)
                .build();
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one room's row says, and what it refuses to say.
 *
 * <h2>How these tests check a number</h2>
 * <p>Two different ways, on purpose. The hand-built captures carry figures chosen by the test, so
 * the expected row is arithmetic the test can state exactly, bit for bit. The real captures come out
 * of a real two-room run under a fixed seed, and there the expectation is rebuilt from the capture's
 * <b>per-server</b> lists - health for the counts, temperature for the average - a route the
 * projection does not take, since it adds up racks instead.
 *
 * @author CPZ
 */
class RoomOperationalProjectionTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;

    private static final RoomCode ROOM_01 = SiteAggregateFixtures.ROOM_01;
    private static final RoomCode ROOM_02 = SiteAggregateFixtures.ROOM_02;

    // Hand-built captures: exact arithmetic

    @Test
    void projectsEveryPublishedFigureOfACompleteRoom() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .tick(7L, 420.0)
                .itPower(400.0, 1_000.0, 600.0)
                .coolingPower(150.0)
                .itEnergy(70.0)
                .ledgerItEnergy(71.5)
                .coolingEnergy(12.0, 3.0)
                .coolingCaptures(100.0, 50.0, 40_000.0)
                .roomCoolingCapacity(100.0, 30_000.0, 40_000.0, 50_000.0)
                .rackCoolingCapacity(50.0, 40_000.0, 60_000.0)
                .servers(10, 8, 31.5, 0.42)
                .ambient(24.0)
                .roomAir(26.25)
                .build();

        RoomOperationalRow row = RoomOperationalProjection.project(ROOM_01, step);

        assertEquals(ROOM_01, row.roomCode());
        assertEquals(7L, row.tickIndex());
        assertEquals(420.0, row.elapsedSeconds());
        assertEquals(400.0, row.idleItPowerWatts());
        assertEquals(1_000.0, row.maxItPowerWatts());
        assertEquals(600.0, row.currentItPowerWatts());
        assertEquals(150.0, row.coolingPowerWatts());
        assertEquals(750.0, row.totalFacilityPowerWatts());
        assertEquals(750.0 / 600.0, row.pue());
        assertEquals(70.0, row.consumedItEnergyWh());
        assertEquals(71.5, row.ledgerConsumedItEnergyWh());
        assertEquals(12.0, row.consumedRoomCoolingEnergyWh());
        assertEquals(3.0, row.consumedRackCoolingEnergyWh());
        assertEquals(15.0, row.consumedCoolingEnergyWh());
        assertEquals(85.0, row.consumedFacilityEnergyWh());
        assertEquals(85.0 / 70.0, row.energyPue());
        assertEquals(10L, row.installedServerCount());
        assertEquals(8L, row.onlineServerCount());
        assertEquals(2L, row.offlineServerCount());
        assertEquals(31.5, row.averageOnlineServerTemperatureCelsius());
        assertEquals(0.42, row.totalItUtilization());
        // 30 000 W of room zones plus 40 000 W actually removed by the rack unit, over 40 000 W of
        // zone capacity plus the 60 000 W the rack unit offers.
        assertEquals(70_000.0, row.usedCoolingCapacityWatts());
        assertEquals(100_000.0, row.availableCoolingCapacityWatts());
        assertEquals(0.7, row.coolingCapacityUtilization());
        assertEquals(24.0, row.ambientTemperatureCelsius());
        assertEquals(26.25, row.roomAirTemperatureCelsius());
        assertTrue(row.hasCoolingPower() && row.hasFacilityLedger() && row.hasCoolingCapacity()
                && row.hasRoomAir() && row.hasOnlineServers());
    }

    @Test
    void keepsTheTwoItAccumulatorsApart() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .coolingPower(100.0)
                .itEnergy(5.0)
                .ledgerItEnergy(9.0)
                .coolingEnergy(1.0, 0.0)
                .coolingCaptures(100.0, 0.0, 0.0)
                .servers(4, 4, 30.0, 0.5)
                .build();

        RoomOperationalRow row = RoomOperationalProjection.project(ROOM_01, step);

        assertEquals(5.0, row.consumedItEnergyWh());
        assertEquals(9.0, row.ledgerConsumedItEnergyWh());
        assertNotEquals(row.consumedItEnergyWh(), row.ledgerConsumedItEnergyWh());
        // energyPue hangs off the tick-stage integrator and never off their sum.
        assertEquals(6.0 / 5.0, row.energyPue());
        assertEquals(6.0, row.consumedFacilityEnergyWh());
    }

    @Test
    void reportsNoServerAverageWhenNobodyIsOnline() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 500.0, 0.0)
                .servers(6, 0, Double.NaN, Double.NaN)
                .ambient(21.75)
                .build();

        RoomOperationalRow row = RoomOperationalProjection.project(ROOM_01, step);

        // The capture keeps a finite value here by falling back to the ambient reading.
        assertEquals(21.75, step.operationalSnapshot().averageOnlineServerTemperatureCelsius());
        assertTrue(Double.isNaN(row.averageOnlineServerTemperatureCelsius()));
        assertTrue(Double.isNaN(row.totalItUtilization()));
        assertEquals(21.75, row.ambientTemperatureCelsius());
        assertEquals(6L, row.installedServerCount());
        assertEquals(0L, row.onlineServerCount());
        assertEquals(6L, row.offlineServerCount());
        assertFalse(row.hasOnlineServers());
    }

    @Test
    void tellsAbsentCoolingFromCoolingThatCostsNothing() {
        DatacenterSimulationStepSnapshot absent = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .itEnergy(5.0)
                .servers(4, 4, 30.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot idle = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .itEnergy(5.0)
                .coolingPower(0.0)
                .coolingEnergy(0.0, 0.0)
                .coolingCaptures(0.0, 0.0, 0.0)
                .servers(4, 4, 30.0, 0.5)
                .build();

        RoomOperationalRow absentRow = RoomOperationalProjection.project(ROOM_01, absent);
        RoomOperationalRow idleRow = RoomOperationalProjection.project(ROOM_01, idle);

        assertTrue(Double.isNaN(absentRow.coolingPowerWatts()));
        assertTrue(Double.isNaN(absentRow.totalFacilityPowerWatts()));
        assertTrue(Double.isNaN(absentRow.pue()));
        assertTrue(Double.isNaN(absentRow.energyPue()));
        assertTrue(Double.isNaN(absentRow.consumedCoolingEnergyWh()));
        assertTrue(Double.isNaN(absentRow.consumedFacilityEnergyWh()));
        assertTrue(Double.isNaN(absentRow.usedCoolingCapacityWatts()));
        assertTrue(Double.isNaN(absentRow.roomAirTemperatureCelsius()));
        assertFalse(absentRow.hasCoolingPower() || absentRow.hasFacilityLedger()
                || absentRow.hasCoolingCapacity() || absentRow.hasRoomAir());

        assertEquals(0.0, idleRow.coolingPowerWatts());
        assertEquals(300.0, idleRow.totalFacilityPowerWatts());
        assertEquals(1.0, idleRow.pue());
        assertEquals(0.0, idleRow.consumedCoolingEnergyWh());
        assertEquals(1.0, idleRow.energyPue());
        assertTrue(idleRow.hasCoolingPower() && idleRow.hasFacilityLedger());
        // IT energy is still reported, so the two rows differ where it matters and nowhere else.
        assertEquals(absentRow.consumedItEnergyWh(), idleRow.consumedItEnergyWh());
    }

    @Test
    void keepsCoolingPowerWithoutTheLedgerThatWouldHaveGivenItsEnergies() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .itEnergy(5.0)
                .coolingPower(60.0)
                .coolingCaptures(60.0, Double.NaN, 0.0)
                .servers(4, 4, 30.0, 0.5)
                .build();

        RoomOperationalRow row = RoomOperationalProjection.project(ROOM_01, step);

        assertEquals(60.0, row.coolingPowerWatts());
        assertEquals(360.0, row.totalFacilityPowerWatts());
        assertEquals(1.2, row.pue());
        assertTrue(row.hasCoolingPower());
        assertFalse(row.hasFacilityLedger());
        assertTrue(Double.isNaN(row.ledgerConsumedItEnergyWh()));
        assertTrue(Double.isNaN(row.consumedRoomCoolingEnergyWh()));
        assertTrue(Double.isNaN(row.consumedRackCoolingEnergyWh()));
        assertTrue(Double.isNaN(row.energyPue()));
        // Absence reaches the energies that depend on the ledger and stops there.
        assertEquals(5.0, row.consumedItEnergyWh());
        assertTrue(row.hasCoolingCapacity());
    }

    @Test
    void reportsZeroCapacityUtilizationWhenNothingIsAvailable() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .itEnergy(5.0)
                .coolingPower(0.0)
                .coolingEnergy(0.0, 0.0)
                .roomCoolingCapacity(0.0, 0.0, 0.0, 0.0)
                .servers(4, 4, 30.0, 0.5)
                .build();

        RoomOperationalRow row = RoomOperationalProjection.project(ROOM_01, step);

        assertEquals(0.0, row.usedCoolingCapacityWatts());
        assertEquals(0.0, row.availableCoolingCapacityWatts());
        assertEquals(0.0, row.coolingCapacityUtilization());
        assertTrue(row.hasCoolingCapacity());
    }

    @Test
    void refusesACaptureOfTickZero() {
        DatacenterSimulationStepSnapshot origin = SiteAggregateFixtures.room()
                .tick(0L, 0.0)
                .itPower(0.0, 500.0, 0.0)
                .servers(4, 0, Double.NaN, Double.NaN)
                .build();

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> RoomOperationalProjection.project(ROOM_01, origin));

        assertTrue(refused.getMessage().contains("confirmed tick"));
    }

    @Test
    void refusesToGuessWhichRoomACaptureBelongsTo() {
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 500.0, 0.0)
                .servers(4, 0, Double.NaN, Double.NaN)
                .build();

        assertThrows(NullPointerException.class, () -> RoomOperationalProjection.project(null, step));
        assertThrows(NullPointerException.class, () -> RoomOperationalProjection.project(ROOM_01, null));
    }

    // Two rooms that share their local codes

    @Test
    void keepsTwoRoomsApartWhenTheirLocalCodesAndRacksRepeat() {
        DatacenterSimulationStepSnapshot first = SiteAggregateFixtures.room()
                .itPower(100.0, 500.0, 300.0)
                .coolingPower(60.0)
                .itEnergy(5.0)
                .coolingEnergy(1.0, 0.0)
                .coolingCaptures(60.0, 0.0, 0.0)
                .servers(4, 4, 30.0, 0.50)
                .ambient(22.0)
                .roomAir(25.0)
                .alsoAsColumnAndGroup()
                .build();
        DatacenterSimulationStepSnapshot second = SiteAggregateFixtures.room()
                .itPower(200.0, 900.0, 450.0)
                .coolingPower(90.0)
                .itEnergy(8.0)
                .coolingEnergy(2.0, 0.5)
                .coolingCaptures(90.0, 0.0, 0.0)
                .servers(9, 6, 34.0, 0.75)
                .ambient(19.5)
                .roomAir(31.0)
                .alsoAsColumnAndGroup()
                .build();

        RoomOperationalRow firstRow = RoomOperationalProjection.project(ROOM_01, first);
        RoomOperationalRow secondRow = RoomOperationalProjection.project(ROOM_02, second);

        // Both captures use the same rack, column and group codes.
        assertEquals(first.operationalSnapshot().racks().keySet(),
                second.operationalSnapshot().racks().keySet());
        assertEquals(first.operationalSnapshot().serverGroups().keySet(),
                second.operationalSnapshot().serverGroups().keySet());
        // Only the room code tells the rows apart, and every figure follows its own room.
        assertEquals(ROOM_01, firstRow.roomCode());
        assertEquals(ROOM_02, secondRow.roomCode());
        assertEquals(25.0, firstRow.roomAirTemperatureCelsius());
        assertEquals(31.0, secondRow.roomAirTemperatureCelsius());
        assertEquals(22.0, firstRow.ambientTemperatureCelsius());
        assertEquals(19.5, secondRow.ambientTemperatureCelsius());
        assertEquals(30.0, firstRow.averageOnlineServerTemperatureCelsius());
        assertEquals(34.0, secondRow.averageOnlineServerTemperatureCelsius());
        assertEquals(4L, firstRow.onlineServerCount());
        assertEquals(6L, secondRow.onlineServerCount());
        assertEquals(0L, firstRow.offlineServerCount());
        assertEquals(3L, secondRow.offlineServerCount());
        assertEquals(1.0, firstRow.consumedRoomCoolingEnergyWh());
        assertEquals(2.5, secondRow.consumedCoolingEnergyWh());
    }

    // Real captures of a real run

    @Test
    void agreesWithRealCapturesCountedTheOtherWayRound() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(scenario(), MINUTE,
                RoomSeedPolicy.of(SEED));
        coordinator.step();
        coordinator.step();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        assertEquals(2, snapshot.rooms().size());
        for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : snapshot.rooms().entrySet()) {
            RoomCode code = entry.getKey();
            DatacenterSimulationStepSnapshot step = entry.getValue();
            RoomOperationalRow row = RoomOperationalProjection.project(code, step);
            String room = code.value();

            List<ServerHealthSnapshot> health = step.healthSnapshot().servers();
            long online = health.stream().filter(server -> server.status() != HardwareStatus.OFFLINE)
                    .count();
            assertEquals(health.size(), row.installedServerCount(), room);
            assertEquals(online, row.onlineServerCount(), room);
            assertEquals(2L, row.tickIndex(), room);
            assertEquals(120.0, row.elapsedSeconds(), room);

            // The projection adds up racks; this adds up servers.
            double temperatureSum = 0.0;
            for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
                if (server.status() != HardwareStatus.OFFLINE)
                    temperatureSum += server.temperatureCelsius();
            assertEquals(temperatureSum / online, row.averageOnlineServerTemperatureCelsius(),
                    Math.ulp(temperatureSum / online) * 64, room);

            DatacenterOperationalSnapshot operational = step.operationalSnapshot();
            assertEquals(step.energySnapshot().consumedEnergyWh(), row.consumedItEnergyWh(), room);
            assertEquals(operational.coolingPowerWatts(), row.coolingPowerWatts(), room);
            assertEquals(operational.pue(), row.pue(), room);
            Optional<FacilityEnergySnapshot> ledger = operational.facilityEnergySnapshot();
            assertTrue(ledger.isPresent(), room);
            assertEquals(ledger.orElseThrow().consumedItEnergyWh(), row.ledgerConsumedItEnergyWh(), room);
            assertEquals(ledger.orElseThrow().consumedCoolingEnergyWh(), row.consumedCoolingEnergyWh(),
                    room);
            assertEquals(operational.roomAirTemperatureCelsius(), row.roomAirTemperatureCelsius(), room);
            assertEquals(step.temperatureSnapshot().ambientTemperatureCelsius(),
                    row.ambientTemperatureCelsius(), room);
            assertTrue(row.hasCoolingCapacity(), room);
            assertEquals(operational.globalCoolingCapacityUtilization().orElseThrow(),
                    row.coolingCapacityUtilization(), room);
        }
    }

    @Test
    void readsTheSameRowTwiceFromTheSameCapture() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(scenario(), MINUTE,
                RoomSeedPolicy.of(SEED));
        coordinator.step();
        DatacenterSimulationStepSnapshot step = coordinator.lastSnapshot().orElseThrow()
                .findRoom(new RoomCode("ROOM-01")).orElseThrow();

        assertEquals(RoomOperationalProjection.project(new RoomCode("ROOM-01"), step),
                RoomOperationalProjection.project(new RoomCode("ROOM-01"), step));
    }

    @Test
    void differsBetweenTwoRoomsOfOneRealRun() {
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(scenario(), MINUTE,
                RoomSeedPolicy.of(SEED));
        coordinator.step();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        RoomOperationalRow first = RoomOperationalProjection.project(new RoomCode("ROOM-01"),
                snapshot.findRoom(new RoomCode("ROOM-01")).orElseThrow());
        RoomOperationalRow second = RoomOperationalProjection.project(new RoomCode("ROOM-02"),
                snapshot.findRoom(new RoomCode("ROOM-02")).orElseThrow());

        assertNotEquals(first, second);
        assertEquals(first.tickIndex(), second.tickIndex());
        assertTrue(first.installedServerCount() > second.installedServerCount());
    }

    // The shape of a row

    @Test
    void holdsNothingButNumbersAndARoomCode() {
        for (RecordComponent component : RoomOperationalRow.class.getRecordComponents()) {
            Class<?> type = component.getType();
            assertTrue(type.isPrimitive() || type == RoomCode.class,
                    "RoomOperationalRow." + component.getName() + " is a " + type.getName()
                            + "; a row must not reach back into a model, a session or a capture");
        }
    }

    @Test
    void refusesARowThatWouldPresentTheAmbientFallbackAsAServerAverage() {
        assertThrows(IllegalArgumentException.class, () -> new RoomOperationalRow(ROOM_01, 1L, 60.0,
                0.0, 100.0, 50.0, Double.NaN, Double.NaN, Double.NaN, 1.0, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 4L, 0L, 24.0, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                24.0, Double.NaN));
    }

    @Test
    void refusesARowWhosePresenceDoesNotHangTogether() {
        // A cooling power with no facility total behind it.
        assertThrows(IllegalArgumentException.class, () -> new RoomOperationalRow(ROOM_01, 1L, 60.0,
                0.0, 100.0, 50.0, 10.0, Double.NaN, Double.NaN, 1.0, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 4L, 4L, 30.0, 0.5, Double.NaN, Double.NaN, Double.NaN,
                24.0, Double.NaN));
        // Half a capacity triple.
        assertThrows(IllegalArgumentException.class, () -> new RoomOperationalRow(ROOM_01, 1L, 60.0,
                0.0, 100.0, 50.0, Double.NaN, Double.NaN, Double.NaN, 1.0, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 4L, 4L, 30.0, 0.5, 10.0, Double.NaN, Double.NaN,
                24.0, Double.NaN));
        // One of the two ledger cooling energies alone.
        assertThrows(IllegalArgumentException.class, () -> new RoomOperationalRow(ROOM_01, 1L, 60.0,
                0.0, 100.0, 50.0, Double.NaN, Double.NaN, Double.NaN, 1.0, 1.0, 1.0,
                Double.NaN, Double.NaN, 4L, 4L, 30.0, 0.5, Double.NaN, Double.NaN, Double.NaN,
                24.0, Double.NaN));
        // More online than installed.
        assertThrows(IllegalArgumentException.class, () -> new RoomOperationalRow(ROOM_01, 1L, 60.0,
                0.0, 100.0, 50.0, Double.NaN, Double.NaN, Double.NaN, 1.0, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 4L, 5L, 30.0, 0.5, Double.NaN, Double.NaN, Double.NaN,
                24.0, Double.NaN));
    }

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }
}

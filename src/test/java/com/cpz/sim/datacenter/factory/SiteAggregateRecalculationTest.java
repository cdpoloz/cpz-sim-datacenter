package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every site total recomputed from the detail underneath it, at a precision the code under test
 * does not have.
 *
 * <p>The published aggregate is never used to build its own expectation. What the expectations are
 * built from is the per-server and per-room detail of the same publication — a different level of
 * the capture — added up with {@link ReferenceArithmetic}, which sums in {@link java.math.BigDecimal}
 * and rounds once. So an aggregator that lost a term, counted one twice or folded an absence into a
 * zero disagrees with the reference rather than with a copy of itself.
 *
 * <p>The loads change from tick to tick on purpose. A run at constant power has an instantaneous
 * {@code PUE} equal to its {@code energyPue}, which is exactly the case in which confusing the two
 * cannot be seen.
 *
 * @author CPZ
 */
class SiteAggregateRecalculationTest {

    @TempDir
    Path temporary;

    private static final Instant START = ScenarioCatalog.START;
    private static final Duration STEP = Duration.ofSeconds(1);
    private static final long SEED = ScenarioCatalog.GLOBAL_SEED;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Watts and watt-hours are compared at 1e-9 of a watt: the model's own figures are exact. */
    private static final double WATT_TOLERANCE = 1e-9;

    // ------------------------------------------------------------------ building the run

    private record Room(DatacenterDefinition definition, ReplayRoomSource source) {
        RoomCode code() {
            return new RoomCode(definition.layout().room().code());
        }
    }

    private Room replayed(String code, double base) throws IOException {
        DatacenterDefinition definition = SiteDatasetFixtures.compositionRoom(code,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        CustomerDataset dataset = SiteDatasetFixtures.datasetFor(definition, "MS09-" + code, base,
                List.of(0, 1, 2, 3, 4, 5), START, START.plusSeconds(6), rows -> { });
        Path workbook = SiteDatasetFixtures.writeWorkbook(dataset,
                temporary.resolve(code + "-" + System.nanoTime() + ".xlsx"));
        return new Room(definition, new ReplayRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                workbook, new RoomDatasetBinding("MS09-" + code, "CPZ-MS08", "v1", "P01"),
                Duration.ofSeconds(2)));
    }

    private static DatacenterSiteCoordinator coordinator(List<Room> rooms, int points) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (Room room : rooms) {
            scoped.add(new RoomScopedDatacenterDefinition(room.definition()));
            entries.add(new SiteDatasetPlan.RoomEntry(room.code(), room.source()));
        }
        return new DatacenterSiteCoordinator(new DatacenterSiteDefinition("Site", scoped), STEP,
                RoomSeedPolicy.of(SEED), SiteDatasetPlan.of(START, points, STEP, entries));
    }

    // ------------------------------------------------------------------ the recalculation

    @Test
    void everySiteTotalIsTheSumOfTheDetailUnderneathIt() throws IOException {
        List<Room> rooms = List.of(replayed("ROOM-01", 20), replayed("ROOM-02", 55));
        List<Double> instantaneousPue = new ArrayList<>();
        List<Double> accumulatedPue = new ArrayList<>();

        try (DatacenterSiteCoordinator site = coordinator(rooms, 6)) {
            for (int point = 1; point <= 6; point++) {
                site.step();
                DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
                SiteOperationalSnapshot aggregate = published.operational();
                Map<RoomCode, DatacenterSimulationStepSnapshot> captures = published.rooms();

                // --- IT power, from the servers themselves, two levels below the site total.
                List<Double> serverWatts = new ArrayList<>();
                List<Double> onlineTemperatures = new ArrayList<>();
                long installed = 0;
                long online = 0;
                for (DatacenterSimulationStepSnapshot room : captures.values()) {
                    for (ServerEnergySnapshot server : room.energySnapshot().servers()) {
                        installed++;
                        serverWatts.add((double) server.currentPowerWatts());
                        if (server.status() != HardwareStatus.OFFLINE) online++;
                    }
                    // The online-weighted temperature of a room is a room figure; the site mean is
                    // over the online servers of the site, which is what the capture reports.
                    onlineTemperatures.add(room.operationalSnapshot()
                            .averageOnlineServerTemperatureCelsius());
                }
                assertEquals(installed, aggregate.servers().installedServerCount(), "installed");
                assertEquals(online, aggregate.servers().onlineServerCount(), "online");
                assertEquals(installed - online, aggregate.servers().offlineServerCount());

                // --- IT power: the sum of the room totals, and of the servers inside them.
                List<Double> roomItWatts = captures.values().stream()
                        .map(room -> room.operationalSnapshot().currentItPowerWatts()).toList();
                double expectedIt = ReferenceArithmetic.sum(roomItWatts);
                assertEquals(expectedIt, aggregate.electrical().currentItPowerWatts(),
                        WATT_TOLERANCE, "site IT power at point " + point);
                assertEquals(ReferenceArithmetic.sum(serverWatts), expectedIt, 1e-6,
                        "the room totals and the servers must agree at point " + point);

                // --- Cooling power: room cooling and rack cooling, each counted once.
                List<Double> roomCoolingWatts = captures.values().stream()
                        .map(room -> room.operationalSnapshot().coolingPowerWatts()).toList();
                double expectedCooling = ReferenceArithmetic.sum(roomCoolingWatts);
                assertEquals(expectedCooling, aggregate.electrical().coolingPowerWatts(),
                        WATT_TOLERANCE, "site cooling power at point " + point);

                // Rack cooling is inside that figure already. Adding it again would double it, and
                // the difference is real: these rooms declare dedicated rack cooling.
                double rackCooling = ReferenceArithmetic.sum(captures.values().stream()
                        .map(room -> room.rackCoolingSnapshot()
                                .map(rack -> rack.totalElectricalPowerWatts())
                                .orElse(0.0)).toList());
                assertTrue(rackCooling > 0.0, "the fixture must really have rack cooling");
                assertNotEquals(expectedCooling + rackCooling,
                        aggregate.electrical().coolingPowerWatts(),
                        "rack cooling is counted once, not twice");

                // --- Facility and the two PUEs.
                double expectedFacility = ReferenceArithmetic.sum(
                        List.of(expectedIt, expectedCooling));
                assertEquals(expectedFacility, aggregate.electrical().totalFacilityPowerWatts(),
                        WATT_TOLERANCE, "facility power at point " + point);
                assertEquals(ReferenceArithmetic.ratioOfSums(List.of(expectedFacility),
                                List.of(expectedIt)),
                        aggregate.electrical().pue(), 1e-12, "instantaneous PUE at point " + point);

                // --- Energies: an amount, from the accumulated detail of each room.
                double expectedItEnergy = ReferenceArithmetic.sum(captures.values().stream()
                        .map(room -> room.facilityEnergySnapshot().orElseThrow()
                                .consumedItEnergyWh()).toList());
                double expectedCoolingEnergy = ReferenceArithmetic.sum(captures.values().stream()
                        .map(room -> room.facilityEnergySnapshot().orElseThrow()
                                .consumedCoolingEnergyWh()).toList());
                assertEquals(expectedItEnergy, aggregate.electrical().consumedItEnergyWh(),
                        WATT_TOLERANCE, "IT energy at point " + point);
                assertEquals(expectedCoolingEnergy,
                        aggregate.electrical().consumedCoolingEnergyWh(), WATT_TOLERANCE);
                assertEquals(ReferenceArithmetic.sum(List.of(expectedItEnergy, expectedCoolingEnergy)),
                        aggregate.electrical().consumedFacilityEnergyWh(), WATT_TOLERANCE);
                assertEquals(ReferenceArithmetic.ratioOfSums(
                                List.of(expectedItEnergy, expectedCoolingEnergy),
                                List.of(expectedItEnergy)),
                        aggregate.electrical().energyPue(), 1e-12, "energy PUE at point " + point);

                // --- Capacity: a quotient of sums, never a mean of the rooms' own quotients.
                List<Double> used = new ArrayList<>();
                List<Double> available = new ArrayList<>();
                for (DatacenterSimulationStepSnapshot room : captures.values()) {
                    var totals = room.operationalSnapshot().coolingCapacityTotals().orElseThrow();
                    used.add(totals.usedWatts());
                    available.add(totals.availableWatts());
                }
                assertEquals(ReferenceArithmetic.sum(used),
                        aggregate.cooling().usedCoolingCapacityWatts().orElseThrow(),
                        WATT_TOLERANCE, "used capacity at point " + point);
                assertEquals(ReferenceArithmetic.sum(available),
                        aggregate.cooling().availableCoolingCapacityWatts().orElseThrow(),
                        WATT_TOLERANCE);
                assertEquals(ReferenceArithmetic.ratioOfSums(used, available),
                        aggregate.cooling().coolingCapacityUtilization().orElseThrow(), 1e-12,
                        "capacity ratio at point " + point);

                instantaneousPue.add(aggregate.electrical().pue());
                accumulatedPue.add(aggregate.electrical().energyPue());

                // --- Air stays in the rooms. Nothing at site level holds it, and the two rooms
                // genuinely differ, so an average of them would be a number with no meaning.
                List<Double> roomAir = captures.values().stream()
                        .map(room -> room.operationalSnapshot().roomAirSnapshot().orElseThrow()
                                .temperatureCelsius()).toList();
                assertEquals(2, roomAir.size());
            }
        }

        // The loads change, so the instantaneous ratio is not the accumulated one. If they were
        // equal, no test could tell the two apart.
        assertNotEquals(instantaneousPue.getFirst(), instantaneousPue.getLast(),
                "the loads must really change");
        boolean separated = false;
        for (int index = 0; index < instantaneousPue.size(); index++)
            if (Math.abs(instantaneousPue.get(index) - accumulatedPue.get(index)) > 1e-6)
                separated = true;
        assertTrue(separated, "a changing load must separate PUE from energyPue");
    }

    // ------------------------------------------------------------------ Wh is W times time

    @Test
    void theAccumulatedEnergyIsThePowerOfEachTickTimesTheStep() throws IOException {
        // Watt-hours are an amount and watts a rate. The accumulated figure of tick k must be the
        // sum of each tick's power over its own step, computed here at full precision and never as
        // "power times the number of ticks".
        List<Room> rooms = List.of(replayed("ROOM-01", 20));
        List<Double> perTickWh = new ArrayList<>();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 6)) {
            for (int point = 1; point <= 6; point++) {
                site.step();
                var electrical = site.lastSnapshot().orElseThrow().operational().electrical();
                perTickWh.add(ReferenceArithmetic.wattHours(
                        electrical.currentItPowerWatts(), STEP));
                assertEquals(ReferenceArithmetic.sum(perTickWh),
                        electrical.consumedItEnergyWh(), 1e-9,
                        "accumulated IT energy at point " + point);
            }
        }
    }

    // ------------------------------------------------------------------ nobody online

    @Test
    void aSiteWithNobodyOnlineHasNoMeanAndNoRatioRatherThanZeroesForThem() throws IOException {
        List<Room> rooms = List.of(replayed("ROOM-01", 20));
        DatacenterDefinition definition = rooms.getFirst().definition();
        try (DatacenterSiteCoordinator site = coordinator(rooms, 4)) {
            site.step();
            var busy = site.lastSnapshot().orElseThrow().operational();
            assertTrue(busy.servers().onlineServerCount() > 0);
            assertTrue(Double.isFinite(busy.electrical().pue()), "a busy site has a PUE");

            // Switch every installed server off between two ticks.
            for (var server : definition.servers())
                site.powerOffServer(ROOM_01,
                        new ServerLocation(server.column(), server.rackCode(), server.slot()));
            site.step();

            var idle = site.lastSnapshot().orElseThrow().operational();
            assertEquals(0L, idle.servers().onlineServerCount(), "nobody online");
            assertEquals(definition.servers().size(), idle.servers().offlineServerCount());

            // An unknown mean, not a mean of zero degrees.
            assertTrue(Double.isNaN(idle.servers().averageOnlineServerTemperatureCelsius()),
                    "the mean temperature of nobody is NaN");
            // A null denominator gives no ratio, not a ratio of zero.
            assertEquals(0.0, idle.electrical().currentItPowerWatts(), WATT_TOLERANCE);
            assertTrue(Double.isNaN(idle.electrical().pue()), "no IT power, no instantaneous PUE");
            // The accumulated one is still finite: energy already consumed does not disappear.
            assertTrue(Double.isFinite(idle.electrical().energyPue()),
                    "the energy already consumed keeps the accumulated ratio meaningful");
            assertTrue(idle.electrical().consumedItEnergyWh() > 0.0);
        }
    }

    // ------------------------------------------------------------------ selective absence

    @Test
    void aSiteRefusesARoomWithNoCoolingAtAll() {
        // The selective-absence branch of the site aggregator cannot be reached from a real run,
        // and this is why: the site composition is the interactive one, and it requires a cooling
        // configuration of every room. So a site never holds a room whose cooling figure is absent.
        //
        // That is worth pinning rather than assuming. The branch itself is covered where it can be
        // reached, by SiteElectricalAggregatorTest, which hands the aggregator a capture with no
        // cooling and requires NaN to spread rather than to become a zero.
        DatacenterDefinition withCooling = SiteDatasetFixtures.compositionRoom("ROOM-01",
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        DatacenterDefinition withoutCooling =
                SiteDatasetFixtures.definition(SiteDatasetFixtures.secondRoom(2));

        DatacenterSiteDefinition site = new DatacenterSiteDefinition("Site", List.of(
                new RoomScopedDatacenterDefinition(withCooling),
                new RoomScopedDatacenterDefinition(withoutCooling)));

        DatacenterBuildException refused = assertThrows(DatacenterBuildException.class,
                () -> new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(SEED)));
        // The refusal names the room by position and by code, so an operator knows which one.
        assertTrue(refused.getMessage().contains("ROOM-02"), refused.getMessage());
        assertTrue(refused.getMessage().contains("rooms[1]"), refused.getMessage());
        assertTrue(refused.getMessage().contains("cooling"), refused.getMessage());
    }

    // ------------------------------------------------------------------ air stays in the room

    @Test
    void theTwoRoomsSolveDifferentAirAndTheSiteNeverAveragesIt() throws IOException {
        List<Room> rooms = List.of(replayed("ROOM-01", 20), replayed("ROOM-02", 55));
        try (DatacenterSiteCoordinator site = coordinator(rooms, 6)) {
            for (int point = 1; point <= 6; point++) site.step();
            var published = site.lastSnapshot().orElseThrow();

            double first = published.findRoom(ROOM_01).orElseThrow().operationalSnapshot()
                    .roomAirSnapshot().orElseThrow().temperatureCelsius();
            double second = published.findRoom(ROOM_02).orElseThrow().operationalSnapshot()
                    .roomAirSnapshot().orElseThrow().temperatureCelsius();
            assertTrue(Double.isFinite(first) && Double.isFinite(second));
            assertNotEquals(first, second, "the two rooms must really solve different air");

            // The site level has no air at all, by construction: SiteElectricalSnapshot,
            // SiteServerSnapshot and SiteCoolingSnapshot together are the whole site aggregate, and
            // not one of them carries an air temperature. There is no field to read and therefore
            // no mean of the two rooms to compare against.
            var aggregate = published.operational();
            assertEquals(2 * 8L, aggregate.servers().installedServerCount());
            assertTrue(Double.isFinite(aggregate.servers()
                    .averageOnlineServerTemperatureCelsius()),
                    "what the site does average is server temperature, which is not room air");
            assertNotEquals(ReferenceArithmetic.mean(List.of(first, second)),
                    aggregate.servers().averageOnlineServerTemperatureCelsius(),
                    "the site mean is not the mean of the two rooms' air");
        }
    }
}

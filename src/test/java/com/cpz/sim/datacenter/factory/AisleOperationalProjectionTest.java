package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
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
 * The aisles of a room, kept apart from the aisles of every other room.
 *
 * <h2>The independent reference</h2>
 * <p>The projection reads {@code serverGroups}, which the operational provider built by walking the
 * locations of each group. The real-run tests here rebuild the same five figures from the
 * <b>per-server</b> captures - energy, temperature and health - grouped by the columns the hot-aisle
 * declaration names, and compare the two. That route touches neither the groups nor the racks the
 * projection adds up.
 *
 * @author CPZ
 */
class AisleOperationalProjectionTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long SEED = 20_261_222L;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // Real runs

    @Test
    void agreesWithTheServersGroupedTheOtherWayRound() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(SEED));
        coordinator.step();
        coordinator.step();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        int checked = 0;
        for (RoomCode room : identity.roomCodes()) {
            DatacenterSimulationStepSnapshot step = snapshot.findRoom(room).orElseThrow();
            Map<String, List<String>> columnsByAisle = declaredColumns(site, room);
            List<AisleOperationalRow> rows =
                    AisleOperationalProjection.project(identity, room, step);

            assertEquals(identity.aisleCodes(room), rows.stream()
                    .map(AisleOperationalRow::aisleCode).toList(), room.value());
            for (AisleOperationalRow row : rows) {
                String where = room.value() + "/" + row.aisleCode();
                Expected expected = rebuild(step, columnsByAisle.get(row.aisleCode()));
                assertEquals(expected.installed, row.installedServerCount(), where);
                assertEquals(expected.online, row.onlineServerCount(), where);
                assertEquals(expected.maximumTemperatureCelsius, row.maximumTemperatureCelsius(),
                        where);
                assertEquals(expected.averageOnlineTemperatureCelsius(),
                        row.averageOnlineTemperatureCelsius(),
                        Math.ulp(row.averageOnlineTemperatureCelsius()) * 64, where);
                assertEquals(expected.currentPowerWatts, row.currentPowerWatts(),
                        Math.ulp(row.currentPowerWatts()) * 64, where);
                assertEquals(room, row.roomCode(), where);
                checked++;
            }
        }
        assertEquals(8, checked, "five aisles in ROOM-01 and three in ROOM-02");
    }

    @Test
    void keepsHomonymousAislesOfTwoRoomsApart() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(SEED));
        coordinator.step();
        DatacenterSiteSnapshot snapshot = coordinator.lastSnapshot().orElseThrow();

        // The two rooms share their aisle codes and their rack locations, down to the last one of
        // the smaller room.
        assertTrue(identity.aisleCodes(ROOM_01).containsAll(identity.aisleCodes(ROOM_02)));
        Set<RackLocation> first = snapshot.findRoom(ROOM_01).orElseThrow()
                .operationalSnapshot().racks().keySet();
        Set<RackLocation> second = snapshot.findRoom(ROOM_02).orElseThrow()
                .operationalSnapshot().racks().keySet();
        assertTrue(first.containsAll(second));
        assertTrue(first.size() > second.size());

        AisleOperationalRow firstHa01 = AisleOperationalProjection
                .project(identity, ROOM_01, snapshot.findRoom(ROOM_01).orElseThrow()).get(0);
        AisleOperationalRow secondHa01 = AisleOperationalProjection
                .project(identity, ROOM_02, snapshot.findRoom(ROOM_02).orElseThrow()).get(0);

        assertEquals("HA01", firstHa01.aisleCode());
        assertEquals("HA01", secondHa01.aisleCode());
        assertEquals(ROOM_01, firstHa01.roomCode());
        assertEquals(ROOM_02, secondHa01.roomCode());
        assertNotEquals(firstHa01, secondHa01);
        assertNotEquals(firstHa01.installedServerCount(), secondHa01.installedServerCount());
    }

    @Test
    void doesNotTakeTheRoomAirForAServerTemperature() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(SEED));
        coordinator.step();
        DatacenterSimulationStepSnapshot step =
                coordinator.lastSnapshot().orElseThrow().findRoom(ROOM_01).orElseThrow();
        RoomOperationalRow room = RoomOperationalProjection.project(ROOM_01, step);

        List<AisleOperationalRow> rows = AisleOperationalProjection.project(identity, ROOM_01, step);

        for (AisleOperationalRow row : rows) {
            // Every aisle reading lies between the coldest and the hottest server of the room, not
            // around the air the room solves.
            assertTrue(row.maximumTemperatureCelsius()
                    >= row.averageOnlineTemperatureCelsius(), row.aisleCode());
            assertNotEquals(room.roomAirTemperatureCelsius(), row.averageOnlineTemperatureCelsius(),
                    row.aisleCode());
            assertNotEquals(room.ambientTemperatureCelsius(), row.averageOnlineTemperatureCelsius(),
                    row.aisleCode());
        }
        assertTrue(room.hasRoomAir());
    }

    // Declared order, absence and refusals

    @Test
    void followsTheDeclaredOrderAndNotTheOrderOfTheGroups() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                aisle("HA30", "C03"), aisle("HA10", "C01"), aisle("HA20", "C02")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(9, 9, 30.0, 0.5)
                .group("HA10", 3, 3, 30.0, 31.0, 100.0)
                .group("HA20", 3, 3, 32.0, 33.0, 100.0)
                .group("HA30", 3, 3, 34.0, 35.0, 100.0)
                .build();

        List<AisleOperationalRow> rows =
                AisleOperationalProjection.project(identity, new RoomCode("ROOM-X"), step);

        assertEquals(List.of("HA30", "HA10", "HA20"),
                rows.stream().map(AisleOperationalRow::aisleCode).toList());
        assertEquals(34.0, rows.get(0).averageOnlineTemperatureCelsius());
        assertEquals(30.0, rows.get(1).averageOnlineTemperatureCelsius());
        assertEquals(32.0, rows.get(2).averageOnlineTemperatureCelsius());
    }

    @Test
    void reportsNoRowForAnAisleThatPublishedNoGroup() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                aisle("HA01", "C01"), aisle("HA02", "C02")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(6, 6, 30.0, 0.5)
                .group("HA01", 3, 3, 30.0, 31.0, 150.0)
                .build();

        List<AisleOperationalRow> rows =
                AisleOperationalProjection.project(identity, new RoomCode("ROOM-X"), step);

        assertEquals(1, rows.size());
        assertEquals("HA01", rows.get(0).aisleCode());
        // The aisle is still declared; only its detail is missing for this tick.
        assertEquals(List.of("HA01", "HA02"), identity.aisleCodes(new RoomCode("ROOM-X")));
    }

    @Test
    void reportsNothingForARoomThatDeclaresNoAisle() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X"));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(6, 6, 30.0, 0.5)
                .build();

        assertEquals(List.of(),
                AisleOperationalProjection.project(identity, new RoomCode("ROOM-X"), step));
        assertEquals(List.of(), identity.aisleCodes(new RoomCode("ROOM-X")));
    }

    @Test
    void refusesAGroupTheRoomDoesNotDeclareAsAnAisle() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X", aisle("HA01", "C01")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(6, 6, 30.0, 0.5)
                .group("HA01", 3, 3, 30.0, 31.0, 150.0)
                .group("CLUSTER-A", 3, 3, 33.0, 34.0, 150.0)
                .build();

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> AisleOperationalProjection.project(identity, new RoomCode("ROOM-X"), step));

        assertTrue(refused.getMessage().contains("CLUSTER-A"));
        assertTrue(refused.getMessage().contains("does not declare"));
        assertFalse(refused.getMessage().contains("HA01,"));
    }

    @Test
    void refusesARoomTheRunDoesNotDeclare() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X", aisle("HA01", "C01")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(6, 6, 30.0, 0.5)
                .build();

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> AisleOperationalProjection.project(identity, new RoomCode("ROOM-GHOST"), step));

        assertTrue(refused.getMessage().contains("ROOM-GHOST"));
        assertThrows(NullPointerException.class,
                () -> AisleOperationalProjection.project(identity, null, step));
        assertThrows(NullPointerException.class,
                () -> AisleOperationalProjection.project(identity, new RoomCode("ROOM-X"), null));
    }

    // Online, installed and the two populations they decide

    @Test
    void keepsTheMaximumOfAnAisleWhoseServersAreAllOffline() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X", aisle("HA01", "C01")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 0.0)
                .itEnergy(5.0)
                .servers(6, 0, Double.NaN, Double.NaN)
                .group("HA01", 6, 0, Double.NaN, 28.5, 0.0)
                .build();

        AisleOperationalRow row = AisleOperationalProjection
                .project(identity, new RoomCode("ROOM-X"), step).get(0);

        assertEquals(6, row.installedServerCount());
        assertEquals(0, row.onlineServerCount());
        assertEquals(6, row.offlineServerCount());
        assertTrue(Double.isNaN(row.averageOnlineTemperatureCelsius()));
        // The maximum covers the installed servers, so an aisle that is entirely offline still has
        // one.
        assertEquals(28.5, row.maximumTemperatureCelsius());
        assertFalse(row.hasOnlineServers());
        assertTrue(row.hasInstalledServers());
        assertEquals(0.0, row.currentPowerWatts());
    }

    @Test
    void reportsNeitherTemperatureForAnAisleWithNoServerAtAll() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X", aisle("HA01", "C99")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        DatacenterSimulationStepSnapshot step = SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0)
                .itEnergy(5.0)
                .servers(6, 6, 30.0, 0.5)
                .group("HA01", 0, 0, Double.NaN, Double.NaN, 0.0)
                .build();

        AisleOperationalRow row = AisleOperationalProjection
                .project(identity, new RoomCode("ROOM-X"), step).get(0);

        assertEquals(0, row.installedServerCount());
        assertTrue(Double.isNaN(row.averageOnlineTemperatureCelsius()));
        assertTrue(Double.isNaN(row.maximumTemperatureCelsius()));
        assertFalse(row.hasInstalledServers());
    }

    @Test
    void refusesARowWhoseTwoPopulationsDoNotHangTogether() {
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, "HA01", 2, 3, 30.0, 31.0, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, "HA01", 2, 0, 30.0, 31.0, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, "HA01", 0, 0, Double.NaN, 31.0, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, "HA01", 2, 2, Double.NaN, 31.0, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, " ", 2, 2, 30.0, 31.0, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> new AisleOperationalRow(ROOM_01, "HA01", 2, 2, 30.0, 31.0, Double.NaN));
    }

    // The detail inside the point

    @Test
    void carriesTheAisleDetailOfEveryRoomInsideOnePoint() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(SEED));
        coordinator.step();

        SiteSeriesPoint point = SiteSeriesProjection.project(identity,
                coordinator.lastSnapshot().orElseThrow());

        assertEquals(8, point.aisles().size());
        assertEquals(List.of("HA01", "HA02", "HA03", "HA04", "HA05"),
                point.aisles(ROOM_01).stream().map(AisleOperationalRow::aisleCode).toList());
        assertEquals(List.of("HA01", "HA02", "HA03"),
                point.aisles(ROOM_02).stream().map(AisleOperationalRow::aisleCode).toList());
        assertEquals(List.of(), point.aisles(new RoomCode("ROOM-GHOST")));
        // Every aisle row belongs to a room the point also carries as a row.
        for (AisleOperationalRow row : point.aisles())
            assertTrue(point.findRoom(row.roomCode()).isPresent());
        // The site's servers are never fewer than what its aisles cover.
        long inAisles = point.aisles().stream()
                .mapToLong(AisleOperationalRow::installedServerCount).sum();
        assertTrue(inAisles <= point.site().installedServerCount());
    }

    @Test
    void refusesAPointWhoseAisleRowsBreakTheOrderOrRepeatAPair() {
        DatacenterSiteDefinition site = siteOf(
                room("ROOM-A", aisle("HA01", "C01"), aisle("HA02", "C02")),
                room("ROOM-B", aisle("HA01", "C01")));
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        SiteSeriesPoint sound = SiteSeriesProjection.project(identity, DatacenterSiteSnapshot.of(site,
                SiteAggregateFixtures.minuteTick(1L),
                ordered(new RoomCode("ROOM-A"), twoAisles(), new RoomCode("ROOM-B"), oneAisle())));
        List<AisleOperationalRow> rows = sound.aisles();
        SiteOperationalRow siteRow = sound.site();
        List<RoomOperationalRow> roomRows = sound.rooms();

        assertEquals(3, rows.size());
        // Rooms out of declared order.
        assertThrows(IllegalArgumentException.class, () -> new SiteSeriesPoint(identity, 1L, siteRow,
                roomRows, List.of(rows.get(2), rows.get(0), rows.get(1))));
        // Aisles of one room out of declared order.
        assertThrows(IllegalArgumentException.class, () -> new SiteSeriesPoint(identity, 1L, siteRow,
                roomRows, List.of(rows.get(1), rows.get(0), rows.get(2))));
        // The same pair twice.
        assertThrows(IllegalArgumentException.class, () -> new SiteSeriesPoint(identity, 1L, siteRow,
                roomRows, List.of(rows.get(0), rows.get(0))));
        // An aisle the room does not declare.
        assertThrows(IllegalArgumentException.class, () -> new SiteSeriesPoint(identity, 1L, siteRow,
                roomRows, List.of(new AisleOperationalRow(new RoomCode("ROOM-A"), "HA99",
                        1, 1, 30.0, 31.0, 10.0))));
        // A room the run does not declare.
        assertThrows(IllegalArgumentException.class, () -> new SiteSeriesPoint(identity, 1L, siteRow,
                roomRows, List.of(new AisleOperationalRow(new RoomCode("ROOM-GHOST"), "HA01",
                        1, 1, 30.0, 31.0, 10.0))));
        // Fewer rows than declared aisles is allowed: it says the detail was unavailable.
        assertEquals(1, new SiteSeriesPoint(identity, 1L, siteRow, roomRows,
                List.of(rows.get(2))).aisles().size());
    }

    // Helpers

    private record Expected(int installed, int online, double onlineTemperatureSum,
            double maximumTemperatureCelsius, double currentPowerWatts) {
        double averageOnlineTemperatureCelsius() {
            return online == 0 ? Double.NaN : onlineTemperatureSum / online;
        }
    }

    /** Rebuilds the five figures of an aisle from the per-server captures and the declaration. */
    private static Expected rebuild(DatacenterSimulationStepSnapshot step, List<String> columns) {
        Map<ServerLocation, ServerTemperatureSnapshot> temperatures = new LinkedHashMap<>();
        for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
            temperatures.put(server.location(), server);
        Map<ServerLocation, ServerEnergySnapshot> energies = new LinkedHashMap<>();
        for (ServerEnergySnapshot server : step.energySnapshot().servers())
            energies.put(server.location(), server);
        List<ServerLocation> members = new ArrayList<>();
        for (ServerHealthSnapshot server : step.healthSnapshot().servers())
            if (columns.contains(server.column())) members.add(server.location());
        members.sort(java.util.Comparator.comparing(ServerLocation::code));

        int installed = 0;
        int online = 0;
        double onlineTemperatureSum = 0.0;
        double maximum = Double.NaN;
        double power = 0.0;
        for (ServerLocation location : members) {
            ServerTemperatureSnapshot temperature = temperatures.get(location);
            installed++;
            power += energies.get(location).currentPowerWatts();
            if (Double.isNaN(maximum) || temperature.temperatureCelsius() > maximum)
                maximum = temperature.temperatureCelsius();
            if (temperature.status() != HardwareStatus.OFFLINE) {
                online++;
                onlineTemperatureSum += temperature.temperatureCelsius();
            }
        }
        return new Expected(installed, online, onlineTemperatureSum, maximum, power);
    }

    private static Map<String, List<String>> declaredColumns(DatacenterSiteDefinition site,
            RoomCode room) {
        Map<String, List<String>> columns = new LinkedHashMap<>();
        for (HotAisleDefinition aisle : site.findRoom(room).orElseThrow().definition().layout()
                .hotAisles())
            columns.put(aisle.code(), aisle.columns());
        return columns;
    }

    private static Map<RoomCode, DatacenterSimulationStepSnapshot> ordered(Object... pairs) {
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2)
            rooms.put((RoomCode) pairs[index], (DatacenterSimulationStepSnapshot) pairs[index + 1]);
        return rooms;
    }

    private static DatacenterSimulationStepSnapshot twoAisles() {
        return SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0).itEnergy(5.0).servers(6, 6, 30.0, 0.5)
                .group("HA01", 3, 3, 30.0, 31.0, 150.0)
                .group("HA02", 3, 3, 32.0, 33.0, 150.0)
                .build();
    }

    private static DatacenterSimulationStepSnapshot oneAisle() {
        return SiteAggregateFixtures.room()
                .itPower(0.0, 900.0, 300.0).itEnergy(5.0).servers(3, 3, 34.0, 0.5)
                .group("HA01", 3, 3, 34.0, 35.0, 300.0)
                .build();
    }

    private static HotAisleDefinition aisle(String code, String... columns) {
        return new HotAisleDefinition(code, List.of(columns));
    }

    private static DatacenterSiteDefinition siteOf(RoomScopedDatacenterDefinition... rooms) {
        return new DatacenterSiteDefinition("aisle fixture", List.of(rooms));
    }

    private static RoomScopedDatacenterDefinition room(String code, HotAisleDefinition... aisles) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code, code), List.of(aisles),
                        base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()));
    }
}

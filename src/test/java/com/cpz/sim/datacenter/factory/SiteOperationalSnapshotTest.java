package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_01;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_02;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_03;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.minuteTick;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.room;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.site;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.siteDefinition;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SiteOperationalSnapshot} and its attachment to {@link DatacenterSiteSnapshot}.
 *
 * <p>Every expected figure is worked out here from the rooms' own published values, with plain
 * arithmetic written out in the test, and never by calling an aggregator a second time.
 *
 * @author CPZ
 */
class SiteOperationalSnapshotTest {

    // ------------------------------------------------------------ composition

    @Test
    void shouldAggregateUnequalRoomsIntoTheThreeAnswersAtOnce() {
        // A big coupled room and a small one, unequal in every quantity.
        DatacenterSimulationStepSnapshot big = room()
                .itPower(20_000.0, 200_000.0, 120_000.0)
                .coolingPower(30_000.0)
                .roomCoolingCapacity(30_000.0, 400_000.0, 500_000.0, 500_000.0)
                .servers(400, 300, 50.0, 0.6)
                .itEnergy(9_000.0)
                .coolingEnergy(1_500.0, 0.0)
                .build();
        DatacenterSimulationStepSnapshot small = room()
                .itPower(1_000.0, 20_000.0, 8_000.0)
                .coolingPower(2_000.0)
                .rackCoolingCapacity(2_000.0, 10_000.0, 50_000.0)
                .servers(40, 20, 70.0, 0.1)
                .itEnergy(1_000.0)
                .coolingEnergy(500.0, 0.0)
                .build();

        SiteOperationalSnapshot site = SiteOperationalSnapshot.of(site(ROOM_01, big, ROOM_02, small));

        // Electricity, by hand.
        assertEquals(21_000.0, site.electrical().idleItPowerWatts());
        assertEquals(220_000.0, site.electrical().maxItPowerWatts());
        assertEquals(128_000.0, site.electrical().currentItPowerWatts());
        assertEquals(32_000.0, site.electrical().coolingPowerWatts());
        assertEquals(160_000.0, site.electrical().totalFacilityPowerWatts());
        assertEquals(160_000.0 / 128_000.0, site.electrical().pue());
        assertEquals(10_000.0, site.electrical().consumedItEnergyWh());
        assertEquals(2_000.0, site.electrical().consumedCoolingEnergyWh());
        assertEquals(12_000.0, site.electrical().consumedFacilityEnergyWh());
        assertEquals(12_000.0 / 10_000.0, site.electrical().energyPue());

        // Servers, by hand: 320 online out of 440 installed.
        assertEquals(440L, site.servers().installedServerCount());
        assertEquals(320L, site.servers().onlineServerCount());
        assertEquals(120L, site.servers().offlineServerCount());
        assertEquals((50.0 * 300 + 70.0 * 20) / 320.0,
                site.servers().averageOnlineServerTemperatureCelsius());
        assertEquals((0.6 * 300 + 0.1 * 20) / 320.0, site.servers().totalItUtilization());

        // Cooling capacity, by hand.
        assertEquals(410_000.0, site.cooling().usedCoolingCapacityWatts().orElseThrow());
        assertEquals(550_000.0, site.cooling().availableCoolingCapacityWatts().orElseThrow());
        assertEquals(410_000.0 / 550_000.0, site.cooling().coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldAggregateASingleRoomAsItself() {
        DatacenterSimulationStepSnapshot only = room()
                .itPower(100.0, 900.0, 500.0)
                .coolingPower(100.0)
                .roomCoolingCapacity(100.0, 3_000.0, 12_000.0, 12_000.0)
                .servers(9, 4, 45.0, 0.25)
                .itEnergy(60.0)
                .coolingEnergy(12.0, 0.0)
                .build();

        SiteOperationalSnapshot site = SiteOperationalSnapshot.of(site(ROOM_01, only));

        assertEquals(500.0, site.electrical().currentItPowerWatts());
        assertEquals(600.0 / 500.0, site.electrical().pue());
        assertEquals(9L, site.servers().installedServerCount());
        assertEquals(45.0, site.servers().averageOnlineServerTemperatureCelsius());
        assertEquals(0.25, site.servers().totalItUtilization());
        assertEquals(0.25, site.cooling().coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldKeepTheThreeAnswersIndependentOfOneAnothersAbsences() {
        // One room reports cooling power but captured no cooling equipment; the other captured the
        // equipment but reports no electrical cooling power and keeps no ledger.
        DatacenterSimulationStepSnapshot electricalOnly = room()
                .itPower(0.0, 10_000.0, 5_000.0)
                .coolingPower(1_000.0)
                .itEnergy(100.0)
                .servers(10, 10, 40.0, 0.5)
                .build();
        DatacenterSimulationStepSnapshot thermalOnly = room()
                .itPower(0.0, 10_000.0, 5_000.0)
                .itEnergy(100.0)
                .servers(10, 10, 60.0, 0.5)
                .build();

        SiteOperationalSnapshot both = SiteOperationalSnapshot.of(
                site(ROOM_01, electricalOnly, ROOM_02, thermalOnly));

        // The electrical absence is total for cooling power, and leaves IT untouched.
        assertFalse(both.electrical().hasCoolingPower());
        assertTrue(Double.isNaN(both.electrical().pue()));
        assertEquals(10_000.0, both.electrical().currentItPowerWatts());
        assertEquals(200.0, both.electrical().consumedItEnergyWh());
        // The thermal absence is its own, and takes nothing electrical with it.
        assertFalse(both.cooling().hasCapacity());
        // And the servers know nothing of either.
        assertEquals(20L, both.servers().onlineServerCount());
        assertEquals(50.0, both.servers().averageOnlineServerTemperatureCelsius());
        assertEquals(0.5, both.servers().totalItUtilization());
    }

    @Test
    void shouldKeepTheAgreedExceptionForMeansWithoutOnlineServers() {
        // Rooms with servers installed and none of them running, each at its own ambient.
        DatacenterSimulationStepSnapshot first = room()
                .itPower(0.0, 10_000.0, 1_000.0)
                .coolingPower(500.0)
                .roomCoolingCapacity(500.0, 100.0, 1_000.0, 1_000.0)
                .servers(50, 0, Double.NaN, Double.NaN)
                .ambient(19.0)
                .build();
        DatacenterSimulationStepSnapshot second = room()
                .itPower(0.0, 10_000.0, 1_000.0)
                .coolingPower(500.0)
                .roomCoolingCapacity(500.0, 100.0, 1_000.0, 1_000.0)
                .servers(30, 0, Double.NaN, Double.NaN)
                .ambient(31.0)
                .build();

        SiteOperationalSnapshot site = SiteOperationalSnapshot.of(site(ROOM_01, first, ROOM_02, second));

        assertEquals(80L, site.servers().installedServerCount());
        assertEquals(0L, site.servers().onlineServerCount());
        assertEquals(80L, site.servers().offlineServerCount());
        assertTrue(Double.isNaN(site.servers().averageOnlineServerTemperatureCelsius()));
        assertTrue(Double.isNaN(site.servers().totalItUtilization()));
        // The other two answers are unaffected by servers having nothing to average.
        assertEquals(2_000.0, site.electrical().currentItPowerWatts());
        assertEquals(3_000.0 / 2_000.0, site.electrical().pue());
        assertEquals(0.1, site.cooling().coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldAggregateMixedRoutesInTheSameSite() {
        // Coupled, uncoupled and bare, together.
        DatacenterSimulationStepSnapshot coupled = room()
                .itPower(0.0, 50_000.0, 30_000.0)
                .coolingPower(6_000.0)
                .roomCoolingCapacity(5_000.0, 20_000.0, 60_000.0, 60_000.0)
                .rackCoolingCapacity(1_000.0, 4_000.0, 20_000.0)
                .servers(100, 80, 48.0, 0.4)
                .itEnergy(2_000.0)
                .coolingEnergy(300.0, 100.0)
                .build();
        DatacenterSimulationStepSnapshot uncoupled = room()
                .itPower(0.0, 50_000.0, 20_000.0)
                .coolingPower(4_000.0)
                .servers(60, 40, 52.0, 0.6)
                .itEnergy(1_000.0)
                .build();

        SiteOperationalSnapshot site = SiteOperationalSnapshot.of(
                site(ROOM_01, coupled, ROOM_02, uncoupled));

        assertEquals(50_000.0, site.electrical().currentItPowerWatts());
        assertEquals(10_000.0, site.electrical().coolingPowerWatts());
        assertEquals(60_000.0 / 50_000.0, site.electrical().pue(), "power is known for both routes");
        assertEquals(3_000.0, site.electrical().consumedItEnergyWh());
        assertTrue(Double.isNaN(site.electrical().energyPue()), "but only one route keeps a ledger");
        assertEquals(120L, site.servers().onlineServerCount());
        assertEquals((48.0 * 80 + 52.0 * 40) / 120.0,
                site.servers().averageOnlineServerTemperatureCelsius());
        assertFalse(site.cooling().hasCapacity(), "and only one route captured cooling equipment");
    }

    @Test
    void shouldRefuseAMapThatIsNullOrEmpty() {
        assertEquals("capturesByRoom cannot be null", assertThrows(NullPointerException.class,
                () -> SiteOperationalSnapshot.of(null)).getMessage());
        assertEquals("capturesByRoom cannot be empty", assertThrows(IllegalArgumentException.class,
                () -> SiteOperationalSnapshot.of(Map.of())).getMessage());
    }

    // ------------------------------------------------------------- attachment

    @Test
    void shouldAttachTheAggregateToEverySiteSnapshotAndKeepTheStructuralHalfIntact() {
        SimulationTick tick = minuteTick(1);
        DatacenterSimulationStepSnapshot first = room()
                .itPower(0.0, 10_000.0, 6_000.0).coolingPower(1_000.0)
                .roomCoolingCapacity(1_000.0, 2_000.0, 8_000.0, 8_000.0)
                .servers(10, 10, 40.0, 0.5).itEnergy(100.0).coolingEnergy(20.0, 0.0).build();
        DatacenterSimulationStepSnapshot second = room()
                .itPower(0.0, 10_000.0, 4_000.0).coolingPower(1_000.0)
                .roomCoolingCapacity(1_000.0, 2_000.0, 2_000.0, 2_000.0)
                .servers(10, 10, 60.0, 0.5).itEnergy(100.0).coolingEnergy(20.0, 0.0).build();
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = site(ROOM_01, first, ROOM_02, second);

        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(siteDefinition(ROOM_01, ROOM_02), tick, captures);

        // The structural half is exactly what MS05c promised.
        assertSame(tick, snapshot.tick());
        assertEquals(List.of(ROOM_01, ROOM_02), List.copyOf(snapshot.rooms().keySet()));
        assertSame(first, snapshot.findRoom(ROOM_01).orElseThrow());
        assertSame(second, snapshot.findRoom(ROOM_02).orElseThrow());
        assertTrue(snapshot.findRoom(ROOM_03).isEmpty());

        // And the aggregate is there, always, computed from those very rooms.
        SiteOperationalSnapshot operational = snapshot.operational();
        assertNotNull(operational);
        assertEquals(10_000.0, operational.electrical().currentItPowerWatts());
        assertEquals(12_000.0 / 10_000.0, operational.electrical().pue());
        assertEquals(20L, operational.servers().onlineServerCount());
        assertEquals(50.0, operational.servers().averageOnlineServerTemperatureCelsius());
        assertEquals(4_000.0, operational.cooling().usedCoolingCapacityWatts().orElseThrow());
        assertEquals(10_000.0, operational.cooling().availableCoolingCapacityWatts().orElseThrow());
        assertEquals(0.4, operational.cooling().coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldAggregateInDeclarationOrderEvenWhenItIsNotAlphabetical() {
        SimulationTick tick = minuteTick(1);
        DatacenterSimulationStepSnapshot one = room().itPower(0.0, 1.0, 1.0).build();
        DatacenterSimulationStepSnapshot tiny = room().itPower(0.0, 1.0e-16, 1.0e-16).build();
        DatacenterSimulationStepSnapshot other = room().itPower(0.0, 1.0e-16, 1.0e-16).build();

        // Declared in reverse alphabetical order, and handed over in a third order again.
        DatacenterSiteDefinition declared = siteDefinition(ROOM_03, ROOM_02, ROOM_01);
        Map<RoomCode, DatacenterSimulationStepSnapshot> handedOver = new LinkedHashMap<>();
        handedOver.put(ROOM_02, tiny);
        handedOver.put(ROOM_01, one);
        handedOver.put(ROOM_03, other);

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(declared, tick, handedOver);

        assertEquals(List.of(ROOM_03, ROOM_02, ROOM_01), List.copyOf(snapshot.rooms().keySet()),
                "the site orders its rooms by declaration, not alphabetically");
        assertEquals(Math.nextUp(1.0), snapshot.operational().electrical().currentItPowerWatts(),
                "and the aggregate is of that same ordered copy");
    }

    @Test
    void shouldComputeTheAggregateFromTheValidatedCopyAndNotFromTheCallersMap() {
        SimulationTick tick = minuteTick(1);
        DatacenterSimulationStepSnapshot first = room()
                .itPower(0.0, 10_000.0, 6_000.0).servers(10, 10, 40.0, 0.5).build();
        DatacenterSimulationStepSnapshot second = room()
                .itPower(0.0, 10_000.0, 4_000.0).servers(10, 10, 60.0, 0.5).build();
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        captures.put(ROOM_01, first);
        captures.put(ROOM_02, second);

        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(siteDefinition(ROOM_01, ROOM_02), tick, captures);
        double whenBuilt = snapshot.operational().electrical().currentItPowerWatts();
        long onlineWhenBuilt = snapshot.operational().servers().onlineServerCount();

        // Everything the caller can still do to its own map.
        captures.clear();
        captures.put(ROOM_03, first);
        captures.put(ROOM_01, second);

        assertEquals(10_000.0, whenBuilt);
        assertEquals(whenBuilt, snapshot.operational().electrical().currentItPowerWatts());
        assertEquals(onlineWhenBuilt, snapshot.operational().servers().onlineServerCount());
        assertEquals(List.of(ROOM_01, ROOM_02), List.copyOf(snapshot.rooms().keySet()));
    }

    @Test
    void shouldReturnNoSnapshotAtAllWhenTheRoomsDoNotAggregate() {
        SimulationTick tick = minuteTick(1);
        // Two rooms whose IT power overflows when added. The structural half would have been fine.
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = site(
                ROOM_01, room().itPower(0.0, 1.0e308, 1.0e308).build(),
                ROOM_02, room().itPower(0.0, 1.0e308, 1.0e308).build());
        DatacenterSiteDefinition declared = siteDefinition(ROOM_01, ROOM_02);

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DatacenterSiteSnapshot.of(declared, tick, captures))
                .getMessage().startsWith("maxItPowerWatts must be finite"),
                "a site is never half aggregated");
    }

    @Test
    void shouldKeepTwoSitesEntirelyApart() {
        SimulationTick tick = minuteTick(1);
        DatacenterSimulationStepSnapshot hot = room()
                .itPower(0.0, 100_000.0, 90_000.0).coolingPower(10_000.0)
                .servers(100, 100, 70.0, 0.9).itEnergy(900.0).build();
        DatacenterSimulationStepSnapshot cold = room()
                .itPower(0.0, 100_000.0, 10_000.0).coolingPower(1_000.0)
                .servers(10, 10, 20.0, 0.1).itEnergy(100.0).build();

        DatacenterSiteSnapshot first =
                DatacenterSiteSnapshot.of(siteDefinition(ROOM_01), tick, site(ROOM_01, hot));
        DatacenterSiteSnapshot second =
                DatacenterSiteSnapshot.of(siteDefinition(ROOM_01), tick, site(ROOM_01, cold));

        assertEquals(90_000.0, first.operational().electrical().currentItPowerWatts());
        assertEquals(10_000.0, second.operational().electrical().currentItPowerWatts());
        assertEquals(70.0, first.operational().servers().averageOnlineServerTemperatureCelsius());
        assertEquals(20.0, second.operational().servers().averageOnlineServerTemperatureCelsius());
        // Building the second changed nothing about the first.
        assertEquals(90_000.0, first.operational().electrical().currentItPowerWatts());
        assertEquals(100L, first.operational().servers().installedServerCount());
    }

    @Test
    void shouldGiveTheSameAggregateForTheSameInputsEveryTime() {
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = site(
                ROOM_01, room().itPower(0.1, 90.7, 30.3).coolingPower(7.7)
                        .roomCoolingCapacity(7.7, 13_333.3, 41_111.1, 41_111.1)
                        .servers(7, 7, 41.3, 0.37).itEnergy(11.1).coolingEnergy(2.2, 1.3).build(),
                ROOM_02, room().itPower(0.2, 80.9, 50.1).coolingPower(1.3)
                        .rackCoolingCapacity(1.3, 777.7, 9_999.9)
                        .servers(13, 11, 53.9, 0.71).itEnergy(13.7).coolingEnergy(3.9, 1.1).build());

        String first = dump(SiteOperationalSnapshot.of(captures));
        for (int run = 0; run < 16; run++)
            assertEquals(first, dump(SiteOperationalSnapshot.of(captures)),
                    "run " + run + " must agree bit for bit");
    }

    // -------------------------------------------------- nothing new in public

    @Test
    void shouldKeepEveryTypeOfTheSiteAggregateInternal() {
        // MS05d added exactly two public members, both on DatacenterOperationalSnapshot and both
        // authorised. Nothing it built for the site itself is public.
        for (Class<?> internal : List.of(SiteOperationalSnapshot.class, SiteElectricalSnapshot.class,
                SiteServerSnapshot.class, SiteCoolingSnapshot.class, SiteElectricalAggregator.class,
                SiteServerAggregator.class, SiteCoolingAggregator.class, CompensatedSum.class,
                DatacenterSiteSnapshot.class))
            assertFalse(Modifier.isPublic(internal.getModifiers()),
                    internal.getSimpleName() + " must stay internal to the factory package");
    }

    /** The whole aggregate as raw bits, so two runs compare exactly. */
    private static String dump(SiteOperationalSnapshot site) {
        StringBuilder bits = new StringBuilder();
        for (double field : new double[]{
                site.electrical().idleItPowerWatts(), site.electrical().maxItPowerWatts(),
                site.electrical().currentItPowerWatts(), site.electrical().coolingPowerWatts(),
                site.electrical().totalFacilityPowerWatts(), site.electrical().pue(),
                site.electrical().consumedItEnergyWh(), site.electrical().consumedCoolingEnergyWh(),
                site.electrical().consumedFacilityEnergyWh(), site.electrical().energyPue(),
                site.servers().averageOnlineServerTemperatureCelsius(),
                site.servers().totalItUtilization()})
            bits.append(Long.toHexString(Double.doubleToRawLongBits(field))).append(' ');
        bits.append(site.servers().installedServerCount()).append(' ')
                .append(site.servers().onlineServerCount()).append(' ')
                .append(site.servers().offlineServerCount()).append(' ');
        for (OptionalDouble field : List.of(site.cooling().usedCoolingCapacityWatts(),
                site.cooling().availableCoolingCapacityWatts(),
                site.cooling().coolingCapacityUtilization()))
            bits.append(field.isEmpty() ? "empty"
                    : Long.toHexString(Double.doubleToRawLongBits(field.orElseThrow()))).append(' ');
        return bits.toString();
    }
}

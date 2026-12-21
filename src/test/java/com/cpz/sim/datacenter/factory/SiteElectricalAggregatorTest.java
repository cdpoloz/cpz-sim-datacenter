package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_01;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_02;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_03;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.room;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.site;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The electrical contract of {@link SiteElectricalAggregator} and {@link SiteElectricalSnapshot}.
 *
 * <p>Every expected figure here is an independent oracle: it is written out as the arithmetic the
 * contract asks for — {@code 100000 + 10000}, {@code 140000 / 110000} — and never as a second call
 * to the code under test. Where a value is exactly representable the comparison is exact, and where
 * it is a quotient the expectation is the same quotient of the same exact rationals, which IEEE-754
 * rounds to the same {@code double}.
 *
 * @author CPZ
 */
class SiteElectricalAggregatorTest {

    // ------------------------------------------------------------------ power

    @Test
    void shouldAddInstalledAndEffectiveItPowerAndCoolingAcrossRooms() {
        // A draws 100 kW of IT and is cooled by 20 kW of room units plus a 5 kW rack unit.
        DatacenterSimulationStepSnapshot first = room()
                .itPower(50_000.0, 150_000.0, 100_000.0)
                .coolingPower(25_000.0)
                .coolingCaptures(20_000.0, 5_000.0, 7_000.0)
                .servers(1, 1, 42.0, 0.5)
                .build();
        // B draws 10 kW of IT and is cooled by 5 kW, with no captures of its own.
        DatacenterSimulationStepSnapshot second = room()
                .itPower(5_000.0, 20_000.0, 10_000.0)
                .coolingPower(5_000.0)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, first, ROOM_02, second));

        assertEquals(55_000.0, site.idleItPowerWatts());
        assertEquals(170_000.0, site.maxItPowerWatts());
        assertEquals(110_000.0, site.currentItPowerWatts());
        assertEquals(30_000.0, site.coolingPowerWatts());
        assertEquals(140_000.0, site.totalFacilityPowerWatts());
        assertEquals(14.0 / 11.0, site.pue());
        assertTrue(site.hasCoolingPower());
    }

    @Test
    void shouldCountRackCoolingOnceAndNeverReadHeatOrJoules() {
        // 5 kW of rack electricity, 7 kW of heat actually removed and 420 kJ integrated over the
        // tick. Only the 5 kW is electrical, and only once: the room already published 25 kW.
        DatacenterSimulationStepSnapshot only = room()
                .itPower(0.0, 150_000.0, 100_000.0)
                .coolingPower(25_000.0)
                .coolingCaptures(20_000.0, 5_000.0, 7_000.0)
                .servers(1, 1, 42.0, 0.5)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, only));

        assertEquals(25_000.0, site.coolingPowerWatts());
        assertEquals(125_000.0, site.totalFacilityPowerWatts());
        assertEquals(1.25, site.pue());
        // What the room really captured, so the numbers above are not accidentally right.
        assertEquals(5_000.0, only.rackCoolingSnapshot().orElseThrow().totalElectricalPowerWatts());
        assertEquals(7_000.0, only.rackCoolingSnapshot().orElseThrow().totalActualCoolingPowerWatts());
        assertEquals(300_000.0, only.rackCoolingSnapshot().orElseThrow().totalElectricalEnergyJoules());
    }

    @Test
    void shouldKeepAGlobalRatioWhenARoomCannotStateOneOfItsOwn() {
        DatacenterSimulationStepSnapshot drawing = room()
                .itPower(0.0, 100_000.0, 100_000.0)
                .coolingPower(20_000.0)
                .build();
        // B draws no IT power at all, so its own PUE is undefined. It is still cooled.
        DatacenterSimulationStepSnapshot idle = room()
                .itPower(0.0, 100_000.0, 0.0)
                .coolingPower(5_000.0)
                .build();

        assertTrue(Double.isNaN(idle.operationalSnapshot().pue()));

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, drawing, ROOM_02, idle));

        assertEquals(100_000.0, site.currentItPowerWatts());
        assertEquals(25_000.0, site.coolingPowerWatts());
        assertEquals(125_000.0, site.totalFacilityPowerWatts());
        assertEquals(1.25, site.pue());
    }

    @Test
    void shouldKeepTheKnownTotalWhenTheWholeSiteDrawsNoItPower() {
        DatacenterSimulationStepSnapshot first = room()
                .itPower(0.0, 100_000.0, 0.0).coolingPower(20_000.0).build();
        DatacenterSimulationStepSnapshot second = room()
                .itPower(0.0, 100_000.0, 0.0).coolingPower(5_000.0).build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, first, ROOM_02, second));

        assertEquals(0.0, site.currentItPowerWatts());
        assertEquals(25_000.0, site.coolingPowerWatts());
        assertEquals(25_000.0, site.totalFacilityPowerWatts());
        assertTrue(Double.isNaN(site.pue()), "a zero denominator leaves the ratio undefined");
        assertTrue(site.hasCoolingPower(), "and takes nothing else with it");
    }

    @Test
    void shouldLoseCoolingTotalAndPowerRatioWhenOneRoomDoesNotReportCoolingPower() {
        DatacenterSimulationStepSnapshot cooled = room()
                .itPower(10_000.0, 100_000.0, 60_000.0).coolingPower(20_000.0).itEnergy(1_000.0).build();
        DatacenterSimulationStepSnapshot uncooled = room()
                .itPower(5_000.0, 50_000.0, 40_000.0).itEnergy(500.0).build();

        assertTrue(Double.isNaN(uncooled.operationalSnapshot().coolingPowerWatts()));

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, cooled, ROOM_02, uncooled));

        assertTrue(Double.isNaN(site.coolingPowerWatts()));
        assertTrue(Double.isNaN(site.totalFacilityPowerWatts()));
        assertTrue(Double.isNaN(site.pue()));
        assertFalse(site.hasCoolingPower());
        // IT power and IT energy are untouched by someone else's missing cooling capture.
        assertEquals(15_000.0, site.idleItPowerWatts());
        assertEquals(150_000.0, site.maxItPowerWatts());
        assertEquals(100_000.0, site.currentItPowerWatts());
        assertEquals(1_500.0, site.consumedItEnergyWh());
    }

    // ----------------------------------------------------------------- energy

    @Test
    void shouldAccumulateTwoHoursOfEnergyWithoutIntegratingWatts() {
        // Hour one at 100 kW of IT, hour two at 50 kW, cooled by a constant 20 kW.
        DatacenterSimulationStepSnapshot firstHour = room()
                .tick(1L, 3_600.0)
                .itPower(0.0, 100_000.0, 100_000.0)
                .coolingPower(20_000.0)
                .itEnergy(100_000.0)
                .coolingEnergy(20_000.0, 0.0)
                .build();
        DatacenterSimulationStepSnapshot secondHour = room()
                .tick(2L, 7_200.0)
                .itPower(0.0, 100_000.0, 50_000.0)
                .coolingPower(20_000.0)
                .itEnergy(150_000.0)
                .coolingEnergy(40_000.0, 0.0)
                .build();

        SiteElectricalSnapshot afterFirst = SiteElectricalAggregator.aggregate(site(ROOM_01, firstHour));
        SiteElectricalSnapshot afterSecond = SiteElectricalAggregator.aggregate(site(ROOM_01, secondHour));

        assertEquals(1.2, afterFirst.pue());
        assertEquals(120_000.0 / 100_000.0, afterFirst.energyPue());

        assertEquals(50_000.0, afterSecond.currentItPowerWatts());
        assertEquals(70_000.0, afterSecond.totalFacilityPowerWatts());
        assertEquals(1.4, afterSecond.pue(), "the last power ratio is of the last instant only");
        assertEquals(150_000.0, afterSecond.consumedItEnergyWh());
        assertEquals(40_000.0, afterSecond.consumedCoolingEnergyWh());
        assertEquals(190_000.0, afterSecond.consumedFacilityEnergyWh());
        assertEquals(190.0 / 150.0, afterSecond.energyPue());
    }

    @Test
    void shouldTakeAccumulatedItEnergyFromTheEnergySnapshotAndNeverFromTheLedger() {
        // The ledger claims 999 Wh of IT; the energy snapshot, which is the one source, says 400.
        DatacenterSimulationStepSnapshot first = room()
                .itPower(0.0, 10_000.0, 1_000.0)
                .coolingPower(200.0)
                .itEnergy(400.0)
                .ledgerItEnergy(999.0)
                .coolingEnergy(100.0, 0.0)
                .build();
        DatacenterSimulationStepSnapshot second = room()
                .itPower(0.0, 10_000.0, 1_000.0)
                .coolingPower(200.0)
                .itEnergy(600.0)
                .ledgerItEnergy(1.0)
                .coolingEnergy(100.0, 0.0)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, first, ROOM_02, second));

        assertEquals(1_000.0, site.consumedItEnergyWh());
        assertEquals(200.0, site.consumedCoolingEnergyWh());
        assertEquals(1_200.0, site.consumedFacilityEnergyWh());
        assertEquals(1.2, site.energyPue());
    }

    @Test
    void shouldKeepWattsAndWattHoursIndependent() {
        // Nothing is drawing IT power now, but the site has consumed IT energy getting here.
        DatacenterSimulationStepSnapshot only = room()
                .itPower(0.0, 100_000.0, 0.0)
                .coolingPower(1_000.0)
                .itEnergy(5_000.0)
                .coolingEnergy(1_000.0, 0.0)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, only));

        assertTrue(Double.isNaN(site.pue()), "no IT power to divide by");
        assertEquals(1_000.0, site.totalFacilityPowerWatts());
        assertEquals(6_000.0, site.consumedFacilityEnergyWh());
        assertEquals(6.0 / 5.0, site.energyPue(), "but plenty of IT energy to divide by");
    }

    @Test
    void shouldLeaveTheEnergyRatioUndefinedWhenNoItEnergyHasBeenConsumed() {
        DatacenterSimulationStepSnapshot only = room()
                .itPower(0.0, 100_000.0, 10_000.0)
                .coolingPower(1_000.0)
                .itEnergy(0.0)
                .coolingEnergy(0.0, 0.0)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(site(ROOM_01, only));

        assertEquals(0.0, site.consumedItEnergyWh());
        assertEquals(0.0, site.consumedFacilityEnergyWh(), "a known zero, not an absence");
        assertTrue(site.hasAccumulatedCoolingEnergy());
        assertTrue(Double.isNaN(site.energyPue()));
        assertEquals(1.1, site.pue(), "and the power ratio is unaffected");
    }

    @Test
    void shouldLoseOnlyAccumulatedCoolingWhenOneRoomKeepsNoLedger() {
        DatacenterSimulationStepSnapshot withLedger = room()
                .itPower(0.0, 100_000.0, 60_000.0)
                .coolingPower(20_000.0)
                .itEnergy(1_000.0)
                .coolingEnergy(300.0, 0.0)
                .build();
        DatacenterSimulationStepSnapshot withoutLedger = room()
                .itPower(0.0, 50_000.0, 40_000.0)
                .coolingPower(5_000.0)
                .itEnergy(500.0)
                .build();

        assertTrue(Double.isNaN(withoutLedger.operationalSnapshot().consumedCoolingEnergyWh()));

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(
                site(ROOM_01, withLedger, ROOM_02, withoutLedger));

        assertTrue(Double.isNaN(site.consumedCoolingEnergyWh()));
        assertTrue(Double.isNaN(site.consumedFacilityEnergyWh()));
        assertTrue(Double.isNaN(site.energyPue()));
        assertFalse(site.hasAccumulatedCoolingEnergy());
        // Accumulated IT energy survives, and so does the whole power side.
        assertEquals(1_500.0, site.consumedItEnergyWh());
        assertEquals(25_000.0, site.coolingPowerWatts());
        assertEquals(125_000.0, site.totalFacilityPowerWatts());
        assertEquals(1.25, site.pue());
    }

    @Test
    void shouldCombineACoupledAndAnUncoupledRoomIntoAKnownPueAndNoTotalEnergy() {
        // The coupled room keeps real captures and a ledger; the uncoupled one reports cooling
        // power and nothing else. The site can still state a PUE, and cannot state an energy PUE.
        DatacenterSimulationStepSnapshot coupled = room()
                .itPower(10_000.0, 120_000.0, 80_000.0)
                .coolingPower(16_000.0)
                .coolingCaptures(12_000.0, 4_000.0, 9_000.0)
                .servers(2, 2, 40.0, 0.6)
                .itEnergy(8_000.0)
                .coolingEnergy(1_200.0, 400.0)
                .build();
        DatacenterSimulationStepSnapshot uncoupled = room()
                .itPower(2_000.0, 40_000.0, 20_000.0)
                .coolingPower(4_000.0)
                .itEnergy(2_000.0)
                .build();

        SiteElectricalSnapshot site = SiteElectricalAggregator.aggregate(
                site(ROOM_01, coupled, ROOM_02, uncoupled));

        assertEquals(100_000.0, site.currentItPowerWatts());
        assertEquals(20_000.0, site.coolingPowerWatts());
        assertEquals(120_000.0, site.totalFacilityPowerWatts());
        assertEquals(1.2, site.pue());
        assertEquals(10_000.0, site.consumedItEnergyWh());
        assertTrue(Double.isNaN(site.consumedCoolingEnergyWh()));
        assertTrue(Double.isNaN(site.consumedFacilityEnergyWh()));
        assertTrue(Double.isNaN(site.energyPue()));
    }

    // ------------------------------------------------------------------ order

    @Test
    void shouldKeepThePrecisionPlainAdditionWouldThrowAway() {
        // One watt and two contributions of 1e-16, each far below half an ulp of 1.0. Added plainly
        // each one vanishes and the site reports a flat 1.0; kept and folded back in, the two
        // together are worth one ulp and the site reports the next double up.
        double epsilon = 1.0e-16;
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().itPower(0.0, 1.0, 1.0).build(),
                ROOM_02, room().itPower(0.0, epsilon, epsilon).build(),
                ROOM_03, room().itPower(0.0, epsilon, epsilon).build());

        assertEquals(Math.nextUp(1.0),
                SiteElectricalAggregator.aggregate(rooms).currentItPowerWatts());
        // What plain addition would have produced, so the assertion above is not vacuous.
        assertEquals(1.0, 1.0 + epsilon + epsilon);
        assertTrue(Math.nextUp(1.0) != 1.0 + epsilon + epsilon);
    }

    @Test
    void shouldNotLetTheDeclarationOrderChangeTheTotal() {
        // The same three rooms in every order. Plain addition made 1 + e + e differ from e + e + 1;
        // compensating removes that sensitivity, and every permutation agrees.
        double epsilon = 1.0e-16;
        DatacenterSimulationStepSnapshot one = room().itPower(0.0, 1.0, 1.0).build();
        DatacenterSimulationStepSnapshot small = room().itPower(0.0, epsilon, epsilon).build();
        DatacenterSimulationStepSnapshot other = room().itPower(0.0, epsilon, epsilon).build();

        List<Map<RoomCode, DatacenterSimulationStepSnapshot>> permutations = List.of(
                site(ROOM_01, one, ROOM_02, small, ROOM_03, other),
                site(ROOM_01, small, ROOM_02, one, ROOM_03, other),
                site(ROOM_01, small, ROOM_02, other, ROOM_03, one),
                site(ROOM_01, other, ROOM_02, one, ROOM_03, small));

        for (Map<RoomCode, DatacenterSimulationStepSnapshot> rooms : permutations)
            assertEquals(Math.nextUp(1.0),
                    SiteElectricalAggregator.aggregate(rooms).currentItPowerWatts(),
                    "every declaration order reaches the same total");

        // And the traversal really is the map's own order: a site is still read front to back.
        assertEquals(List.of(ROOM_01, ROOM_02, ROOM_03),
                List.copyOf(permutations.getFirst().keySet()));
    }

    @Test
    void shouldReturnTheSameResultForTheSameInput() {
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().itPower(1.0, 7.0, 3.0).coolingPower(0.7).itEnergy(11.0)
                        .coolingEnergy(2.0, 1.0).build(),
                ROOM_02, room().itPower(2.0, 9.0, 5.0).coolingPower(1.3).itEnergy(13.0)
                        .coolingEnergy(3.0, 1.0).build());

        assertEquals(SiteElectricalAggregator.aggregate(rooms), SiteElectricalAggregator.aggregate(rooms));
    }

    @Test
    void shouldReproduceEveryFieldBitForBitAcrossRepeatedRuns() {
        // Figures chosen so that none of the ten fields is exactly representable, which is where a
        // non-deterministic summation would show up first.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().itPower(0.1, 90.7, 30.3).coolingPower(7.7).itEnergy(11.1)
                        .coolingEnergy(2.2, 1.3).build(),
                ROOM_02, room().itPower(0.2, 80.9, 50.1).coolingPower(1.3).itEnergy(13.7)
                        .coolingEnergy(3.9, 1.1).build(),
                ROOM_03, room().itPower(0.3, 70.3, 20.7).coolingPower(0.9).itEnergy(17.3)
                        .coolingEnergy(5.1, 1.7).build());

        String first = dump(SiteElectricalAggregator.aggregate(rooms));
        for (int run = 0; run < 16; run++)
            assertEquals(first, dump(SiteElectricalAggregator.aggregate(rooms)),
                    "run " + run + " must agree bit for bit");
    }

    /** Every field of a site electrical result, as raw bits, so two runs compare exactly. */
    private static String dump(SiteElectricalSnapshot site) {
        double[] fields = {
                site.idleItPowerWatts(), site.maxItPowerWatts(), site.currentItPowerWatts(),
                site.coolingPowerWatts(), site.totalFacilityPowerWatts(), site.pue(),
                site.consumedItEnergyWh(), site.consumedCoolingEnergyWh(),
                site.consumedFacilityEnergyWh(), site.energyPue()
        };
        StringBuilder bits = new StringBuilder();
        for (double field : fields)
            bits.append(Long.toHexString(Double.doubleToRawLongBits(field))).append(' ');
        return bits.toString();
    }

    // ------------------------------------------------------- refused captures

    @Test
    void shouldRefuseAMapThatIsNullOrEmptyOrHoldsNothing() {
        assertEquals("capturesByRoom cannot be null", assertThrows(NullPointerException.class,
                () -> SiteElectricalAggregator.aggregate(null)).getMessage());
        assertEquals("capturesByRoom cannot be empty", assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(Map.of())).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullKey = new HashMap<>();
        nullKey.put(null, room().build());
        assertEquals("capturesByRoom cannot contain a null room code",
                assertThrows(NullPointerException.class,
                        () -> SiteElectricalAggregator.aggregate(nullKey)).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullValue = new HashMap<>();
        nullValue.put(ROOM_01, null);
        assertEquals("capturesByRoom['ROOM-01'] cannot be null",
                assertThrows(NullPointerException.class,
                        () -> SiteElectricalAggregator.aggregate(nullValue)).getMessage());
    }

    @Test
    void shouldRefuseSumsThatOverflowRatherThanPublishAnInfinity() {
        Map<RoomCode, DatacenterSimulationStepSnapshot> power = site(
                ROOM_01, room().itPower(0.0, 1.0e308, 1.0e308).build(),
                ROOM_02, room().itPower(0.0, 1.0e308, 1.0e308).build());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(power))
                .getMessage().startsWith("maxItPowerWatts must be finite and >= 0"));

        Map<RoomCode, DatacenterSimulationStepSnapshot> cooling = site(
                ROOM_01, room().itPower(0.0, 1.0, 1.0).coolingPower(1.0e308).build(),
                ROOM_02, room().itPower(0.0, 1.0, 1.0).coolingPower(1.0e308).build());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(cooling))
                .getMessage().startsWith("the coolingPowerWatts the rooms did report do not add up"));

        Map<RoomCode, DatacenterSimulationStepSnapshot> energy = site(
                ROOM_01, room().itEnergy(1.0e308).build(),
                ROOM_02, room().itEnergy(1.0e308).build());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(energy))
                .getMessage().startsWith("consumedItEnergyWh must be finite and >= 0"));
    }

    @Test
    void shouldCheckTheKnownSubtotalEvenWhenAnotherContributionIsAbsent() {
        // ROOM-01 reports no cooling at all, so the site's cooling power will be absent whatever
        // the others say. The others still overflow, and a broken site must not be published as a
        // merely incomplete one: NaN would have absorbed the infinity and hidden it.
        Map<RoomCode, DatacenterSimulationStepSnapshot> power = site(
                ROOM_01, room().itPower(0.0, 10.0, 10.0).build(),
                ROOM_02, room().itPower(0.0, 10.0, 10.0).coolingPower(1.0e308).build(),
                ROOM_03, room().itPower(0.0, 10.0, 10.0).coolingPower(1.0e308).build());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(power))
                .getMessage().startsWith("the coolingPowerWatts the rooms did report do not add up"));

        // The same for accumulated energy, whose absence is an absent ledger rather than no cooling.
        Map<RoomCode, DatacenterSimulationStepSnapshot> energy = site(
                ROOM_01, room().itPower(0.0, 10.0, 10.0).coolingPower(1.0).itEnergy(1.0).build(),
                ROOM_02, room().itPower(0.0, 10.0, 10.0).coolingPower(1.0).itEnergy(1.0)
                        .coolingEnergy(1.0e308, 0.0).build(),
                ROOM_03, room().itPower(0.0, 10.0, 10.0).coolingPower(1.0).itEnergy(1.0)
                        .coolingEnergy(1.0e308, 0.0).build());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteElectricalAggregator.aggregate(energy))
                .getMessage().startsWith("the consumedCoolingEnergyWh the rooms did report do not add up"));
    }

    @Test
    void shouldRefuseAnInfiniteCoolingPowerNoRoomCouldHavePublished() {
        // A room cannot publish an infinite cooling power: its own capture refuses it first. The
        // guard is kept here so the aggregator does not depend on a distant class's invariant.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> room().itPower(0.0, 10.0, 10.0).coolingPower(Double.POSITIVE_INFINITY).build())
                .getMessage().startsWith("coolingPowerWatts must be finite and >= 0"));
    }

    // ------------------------------------------------- the snapshot's own gate

    @Test
    void shouldRefuseAnItFigureThatIsAbsentOrNegative() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> electrical(Double.NaN, 1.0, 1.0, 1.0))
                .getMessage().startsWith("idleItPowerWatts must be finite and >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> electrical(-1.0, 1.0, 1.0, 1.0))
                .getMessage().startsWith("idleItPowerWatts must be finite and >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> electrical(0.0, 1.0, 1.0, Double.NaN))
                .getMessage().startsWith("consumedItEnergyWh must be finite and >= 0"));
    }

    @Test
    void shouldRefuseIncoherentInstalledCapacity() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> electrical(5.0, 1.0, 1.0, 0.0))
                .getMessage().startsWith("idleItPowerWatts must not exceed maxItPowerWatts"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> electrical(0.0, 1.0, 5.0, 0.0))
                .getMessage().startsWith("currentItPowerWatts must not exceed maxItPowerWatts"));
    }

    @Test
    void shouldRefuseATotalOrARatioThatDoesNotMatchTheFiguresItClaimsToComeFrom() {
        // A total that is not the sum.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, 20.0, 999.0, 1.2, 0.0, Double.NaN, Double.NaN, Double.NaN))
                .getMessage().startsWith("totalFacilityPowerWatts must equal currentItPowerWatts plus"));
        // A ratio that is not the quotient.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, 20.0, 120.0, 1.9, 0.0, Double.NaN, Double.NaN, Double.NaN))
                .getMessage().startsWith("pue must equal totalFacilityPowerWatts divided by"));
        // A ratio invented where the denominator is zero.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 100.0, 0.0, 20.0, 20.0, 1.0, 0.0, Double.NaN, Double.NaN, Double.NaN))
                .getMessage().startsWith("pue must be absent when currentItPowerWatts is zero"));
        // A ratio kept where the contribution it needs is absent.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, Double.NaN, Double.NaN, 1.2, 0.0, Double.NaN, Double.NaN, Double.NaN))
                .getMessage().startsWith("pue must be absent when coolingPowerWatts is absent"));
        // Half a group: a total without the contribution that makes it.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, Double.NaN, 120.0, Double.NaN, 0.0, Double.NaN, Double.NaN, Double.NaN))
                .getMessage().startsWith("coolingPowerWatts and totalFacilityPowerWatts must be known"));
    }

    @Test
    void shouldRefuseAnEnergyTotalOrRatioThatDoesNotMatchEither() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 1.0, 1.0, Double.NaN, Double.NaN, Double.NaN, 100.0, 20.0, 999.0, 1.2))
                .getMessage().startsWith("consumedFacilityEnergyWh must equal consumedItEnergyWh plus"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 1.0, 1.0, Double.NaN, Double.NaN, Double.NaN, 100.0, 20.0, 120.0, 1.9))
                .getMessage().startsWith("energyPue must equal consumedFacilityEnergyWh divided by"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new SiteElectricalSnapshot(
                0.0, 1.0, 1.0, Double.NaN, Double.NaN, Double.NaN, 0.0, 20.0, 20.0, 1.0))
                .getMessage().startsWith("energyPue must be absent when consumedItEnergyWh is zero"));
    }

    @Test
    void shouldAcceptTheTwoGroupsDisagreeingAboutWhatIsKnown() {
        // Power known, energy absent: a site that reports cooling power but keeps no ledger.
        SiteElectricalSnapshot powerOnly = new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, 20.0, 120.0, 1.2, 50.0, Double.NaN, Double.NaN, Double.NaN);
        assertTrue(powerOnly.hasCoolingPower());
        assertFalse(powerOnly.hasAccumulatedCoolingEnergy());

        // And the mirror image, which the two groups being independent also permits.
        SiteElectricalSnapshot energyOnly = new SiteElectricalSnapshot(
                0.0, 100.0, 100.0, Double.NaN, Double.NaN, Double.NaN, 50.0, 10.0, 60.0, 60.0 / 50.0);
        assertFalse(energyOnly.hasCoolingPower());
        assertTrue(energyOnly.hasAccumulatedCoolingEnergy());
    }

    /** A snapshot with only the four mandatory IT figures set, for the checks that need no more. */
    private static SiteElectricalSnapshot electrical(double idle, double max, double current, double itWh) {
        return new SiteElectricalSnapshot(idle, max, current, Double.NaN, Double.NaN, Double.NaN,
                itWh, Double.NaN, Double.NaN, Double.NaN);
    }
}

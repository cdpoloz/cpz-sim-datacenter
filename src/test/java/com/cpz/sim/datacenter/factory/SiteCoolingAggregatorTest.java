package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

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
 * The thermal-capacity contract of {@link SiteCoolingAggregator} and {@link SiteCoolingSnapshot}.
 *
 * <p>The headline expectation is the one the stage states outright: rooms of 400/500 kW and
 * 10/50 kW make a site of 410000/550000 W, and the site's fraction is the quotient of those sums
 * rather than any average of the rooms' own fractions.
 *
 * @author CPZ
 */
class SiteCoolingAggregatorTest {

    // --------------------------------------------------------------- the sums

    @Test
    void shouldDivideTheSummedTotalsAndNeverAverageTheRoomsOwnFractions() {
        // 400 kW of 500 kW in one room, 10 kW of 50 kW in another.
        DatacenterSimulationStepSnapshot large = room()
                .coolingPower(1_000.0)
                .roomCoolingCapacity(1_000.0, 400_000.0, 500_000.0, 500_000.0)
                .build();
        DatacenterSimulationStepSnapshot small = room()
                .coolingPower(200.0)
                .rackCoolingCapacity(200.0, 10_000.0, 50_000.0)
                .build();

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(site(ROOM_01, large, ROOM_02, small));

        assertEquals(410_000.0, site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(550_000.0, site.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(410_000.0 / 550_000.0, site.coolingCapacityUtilization().orElseThrow());
        assertTrue(site.hasCapacity());

        // A mean of the two rooms' own fractions would have been a different, wrong number.
        double meanOfFractions = (400_000.0 / 500_000.0 + 10_000.0 / 50_000.0) / 2.0;
        assertTrue(site.coolingCapacityUtilization().orElseThrow() != meanOfFractions);
    }

    @Test
    void shouldReuseTheRoomsOwnTotalsRatherThanRecomputeThem() {
        DatacenterSimulationStepSnapshot large = room()
                .coolingPower(1_000.0)
                .roomCoolingCapacity(1_000.0, 400_000.0, 500_000.0, 500_000.0)
                .build();
        DatacenterSimulationStepSnapshot small = room()
                .coolingPower(200.0)
                .rackCoolingCapacity(200.0, 10_000.0, 50_000.0)
                .build();

        // What each room publishes on its own, through the one shared calculation.
        assertEquals(400_000.0,
                large.operationalSnapshot().coolingCapacityTotals().orElseThrow().usedWatts());
        assertEquals(500_000.0,
                large.operationalSnapshot().coolingCapacityTotals().orElseThrow().availableWatts());
        assertEquals(10_000.0,
                small.operationalSnapshot().coolingCapacityTotals().orElseThrow().usedWatts());
        assertEquals(50_000.0,
                small.operationalSnapshot().coolingCapacityTotals().orElseThrow().availableWatts());

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(site(ROOM_01, large, ROOM_02, small));

        assertEquals(400_000.0 + 10_000.0, site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(500_000.0 + 50_000.0, site.availableCoolingCapacityWatts().orElseThrow());
    }

    @Test
    void shouldAddRoomZonesAndRackUnitsOfTheSameRoomTogether() {
        // One room with both kinds of capture: 400 kW of 500 kW by zone, 10 kW of 50 kW by rack.
        DatacenterSimulationStepSnapshot both = room()
                .coolingPower(1_200.0)
                .roomCoolingCapacity(1_000.0, 400_000.0, 500_000.0, 500_000.0)
                .rackCoolingCapacity(200.0, 10_000.0, 50_000.0)
                .build();

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(site(ROOM_01, both));

        assertEquals(410_000.0, site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(550_000.0, site.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(410_000.0 / 550_000.0, site.coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldAcceptARoomWithOnlyZonesAndARoomWithOnlyRacks() {
        DatacenterSimulationStepSnapshot roomOnly = room()
                .coolingPower(900.0)
                .roomCoolingCapacity(900.0, 30_000.0, 60_000.0, 60_000.0)
                .build();
        DatacenterSimulationStepSnapshot rackOnly = room()
                .coolingPower(300.0)
                .rackCoolingCapacity(300.0, 20_000.0, 40_000.0)
                .build();

        assertTrue(roomOnly.operationalSnapshot().roomCoolingSnapshot().isPresent());
        assertTrue(roomOnly.operationalSnapshot().rackCoolingSnapshot().isEmpty());
        assertTrue(rackOnly.operationalSnapshot().roomCoolingSnapshot().isEmpty());
        assertTrue(rackOnly.operationalSnapshot().rackCoolingSnapshot().isPresent());

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(
                site(ROOM_01, roomOnly, ROOM_02, rackOnly));

        assertEquals(50_000.0, site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(100_000.0, site.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(0.5, site.coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldLeaveDisabledEquipmentContributingNothingToEitherTotal() {
        DatacenterSimulationStepSnapshot working = room()
                .coolingPower(900.0)
                .roomCoolingCapacity(900.0, 30_000.0, 60_000.0, 60_000.0)
                .build();
        // A rack unit that is enabled but extracting nothing, with no nominal capacity either.
        DatacenterSimulationStepSnapshot idle = room()
                .coolingPower(0.0)
                .rackCoolingCapacity(0.0, 0.0, 0.0)
                .build();

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(site(ROOM_01, working, ROOM_02, idle));

        assertEquals(30_000.0, site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(60_000.0, site.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(0.5, site.coolingCapacityUtilization().orElseThrow());
    }

    // ------------------------------------------------- zero, and real absence

    @Test
    void shouldTellAKnownZeroApartFromAnAbsence() {
        // Captured, and both quantities zero: the site knows it used none of no capacity.
        DatacenterSimulationStepSnapshot knownZero = room()
                .coolingPower(0.0)
                .roomCoolingCapacity(0.0, 0.0, 0.0, 0.0)
                .build();

        SiteCoolingSnapshot zero = SiteCoolingAggregator.aggregate(site(ROOM_01, knownZero));

        assertTrue(zero.hasCapacity());
        assertEquals(0.0, zero.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(0.0, zero.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(0.0, zero.coolingCapacityUtilization().orElseThrow(),
                "zero available capacity is a fraction of zero, not a gap");

        // Not captured at all: the site has nothing to say about any of the three.
        DatacenterSimulationStepSnapshot uncaptured = room().build();
        SiteCoolingSnapshot absent = SiteCoolingAggregator.aggregate(site(ROOM_01, uncaptured));

        assertFalse(absent.hasCapacity());
        assertEquals(OptionalDouble.empty(), absent.usedCoolingCapacityWatts());
        assertEquals(OptionalDouble.empty(), absent.availableCoolingCapacityWatts());
        assertEquals(OptionalDouble.empty(), absent.coolingCapacityUtilization());
    }

    @Test
    void shouldLoseAllThreeFiguresWhenASingleRoomCapturedNoCooling() {
        DatacenterSimulationStepSnapshot first = room()
                .coolingPower(1_000.0)
                .roomCoolingCapacity(1_000.0, 400_000.0, 500_000.0, 500_000.0)
                .build();
        DatacenterSimulationStepSnapshot second = room()
                .coolingPower(200.0)
                .rackCoolingCapacity(200.0, 10_000.0, 50_000.0)
                .build();
        DatacenterSimulationStepSnapshot uncaptured = room().build();

        assertTrue(uncaptured.operationalSnapshot().coolingCapacityTotals().isEmpty());

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(
                site(ROOM_01, first, ROOM_02, second, ROOM_03, uncaptured));

        assertFalse(site.hasCapacity());
        assertEquals(OptionalDouble.empty(), site.usedCoolingCapacityWatts());
        assertEquals(OptionalDouble.empty(), site.availableCoolingCapacityWatts());
        assertEquals(OptionalDouble.empty(), site.coolingCapacityUtilization());
    }

    // ------------------------------------------- allocation, order, precision

    @Test
    void shouldKeepTheAllocationCheckOfEachRoomRatherThanCompensateItAwaySomewhereElse() {
        // The room model tolerates an allocation above enabled capacity only within 1e-9 relative;
        // 100000 W therefore tolerates 1e-4 W of excess and no more.
        DatacenterSimulationStepSnapshot inside = room()
                .coolingPower(500.0)
                .roomCoolingCapacity(500.0, 100_000.00005, 100_000.00005, 100_000.0)
                .build();
        assertEquals(1.0, SiteCoolingAggregator.aggregate(site(ROOM_01, inside))
                .coolingCapacityUtilization().orElseThrow());

        DatacenterSimulationStepSnapshot outside = room()
                .coolingPower(500.0)
                .roomCoolingCapacity(500.0, 100_000.0002, 100_000.0002, 100_000.0)
                .build();
        DatacenterSimulationStepSnapshot healthy = room()
                .coolingPower(500.0)
                .roomCoolingCapacity(500.0, 10_000.0, 500_000.0, 500_000.0)
                .build();

        // Even paired with a room that has capacity to spare, the broken room is still refused.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(ROOM_01, healthy, ROOM_02, outside);
        assertTrue(assertThrows(IllegalStateException.class,
                () -> SiteCoolingAggregator.aggregate(rooms))
                .getMessage().startsWith("room zone allocation exceeds enabled room cooling capacity"));
    }

    @Test
    void shouldKeepThePrecisionPlainAdditionWouldThrowAway() {
        double epsilon = 1.0e-16;
        DatacenterSimulationStepSnapshot one = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, 1.0, 1.0, 1.0).build();
        DatacenterSimulationStepSnapshot tiny = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, epsilon, epsilon, epsilon).build();
        DatacenterSimulationStepSnapshot other = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, epsilon, epsilon, epsilon).build();

        SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(
                site(ROOM_01, one, ROOM_02, tiny, ROOM_03, other));

        assertEquals(Math.nextUp(1.0), site.usedCoolingCapacityWatts().orElseThrow());
        assertEquals(Math.nextUp(1.0), site.availableCoolingCapacityWatts().orElseThrow());
        assertEquals(1.0, 1.0 + epsilon + epsilon, "which is what plain addition would have given");
    }

    @Test
    void shouldNotLetTheDeclarationOrderChangeEitherTotal() {
        double epsilon = 1.0e-16;
        DatacenterSimulationStepSnapshot one = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, 1.0, 1.0, 1.0).build();
        DatacenterSimulationStepSnapshot tiny = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, epsilon, epsilon, epsilon).build();
        DatacenterSimulationStepSnapshot other = room()
                .coolingPower(1.0).roomCoolingCapacity(1.0, epsilon, epsilon, epsilon).build();

        List<Map<RoomCode, DatacenterSimulationStepSnapshot>> permutations = List.of(
                site(ROOM_01, one, ROOM_02, tiny, ROOM_03, other),
                site(ROOM_01, tiny, ROOM_02, one, ROOM_03, other),
                site(ROOM_01, tiny, ROOM_02, other, ROOM_03, one));

        for (Map<RoomCode, DatacenterSimulationStepSnapshot> rooms : permutations) {
            SiteCoolingSnapshot site = SiteCoolingAggregator.aggregate(rooms);
            assertEquals(Math.nextUp(1.0), site.usedCoolingCapacityWatts().orElseThrow());
            assertEquals(Math.nextUp(1.0), site.availableCoolingCapacityWatts().orElseThrow());
        }
    }

    @Test
    void shouldReproduceEveryFigureBitForBitAcrossRepeatedRuns() {
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().coolingPower(7.7)
                        .roomCoolingCapacity(7.7, 13_333.3, 41_111.1, 41_111.1).build(),
                ROOM_02, room().coolingPower(1.3)
                        .rackCoolingCapacity(1.3, 777.7, 9_999.9).build(),
                ROOM_03, room().coolingPower(0.9)
                        .roomCoolingCapacity(0.9, 0.333, 70_707.7, 70_707.7).build());

        SiteCoolingSnapshot first = SiteCoolingAggregator.aggregate(rooms);
        String bits = dump(first);
        for (int run = 0; run < 16; run++)
            assertEquals(bits, dump(SiteCoolingAggregator.aggregate(rooms)),
                    "run " + run + " must agree bit for bit");
    }

    // -------------------------------------------------------- refused captures

    @Test
    void shouldRefuseAMapThatIsNullOrEmptyOrHoldsNothing() {
        assertEquals("capturesByRoom cannot be null", assertThrows(NullPointerException.class,
                () -> SiteCoolingAggregator.aggregate(null)).getMessage());
        assertEquals("capturesByRoom cannot be empty", assertThrows(IllegalArgumentException.class,
                () -> SiteCoolingAggregator.aggregate(Map.of())).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullKey = new HashMap<>();
        nullKey.put(null, room().build());
        assertEquals("capturesByRoom cannot contain a null room code",
                assertThrows(NullPointerException.class,
                        () -> SiteCoolingAggregator.aggregate(nullKey)).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullValue = new HashMap<>();
        nullValue.put(ROOM_01, null);
        assertEquals("capturesByRoom['ROOM-01'] cannot be null",
                assertThrows(NullPointerException.class,
                        () -> SiteCoolingAggregator.aggregate(nullValue)).getMessage());
    }

    @Test
    void shouldCheckTheKnownSubtotalEvenWhenAnotherRoomCapturedNothing() {
        // ROOM-01 captured nothing, so the site figures will be absent whatever the others say.
        // The others still overflow, and that must be reported rather than swallowed by the absence.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().build(),
                ROOM_02, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build(),
                ROOM_03, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteCoolingAggregator.aggregate(rooms))
                .getMessage().startsWith("the usedCoolingCapacityWatts the rooms did capture do not add up"));
    }

    @Test
    void shouldCheckTheKnownSubtotalsTheSameWayWhetherTheSiteFiguresSurviveOrNot() {
        // The soundness of what the rooms did capture is not conditional on the result being
        // published: the same checks run when another room's absence is about to discard it.
        Map<RoomCode, DatacenterSimulationStepSnapshot> published = site(
                ROOM_01, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build(),
                ROOM_02, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build());
        String whenPublished = assertThrows(IllegalArgumentException.class,
                () -> SiteCoolingAggregator.aggregate(published)).getMessage();

        Map<RoomCode, DatacenterSimulationStepSnapshot> discarded = site(
                ROOM_01, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build(),
                ROOM_02, room().coolingPower(1.0)
                        .roomCoolingCapacity(1.0, 1.0e308, 1.0e308, 1.0e308).build(),
                ROOM_03, room().build());
        String whenDiscarded = assertThrows(IllegalArgumentException.class,
                () -> SiteCoolingAggregator.aggregate(discarded)).getMessage();

        assertEquals(whenPublished, whenDiscarded);
        assertTrue(whenPublished.startsWith("the usedCoolingCapacityWatts the rooms did capture"));
    }

    // ------------------------------------------------- the snapshot's own gate

    @Test
    void shouldRefuseFiguresThatDisagreeAboutWhetherTheSiteHasAnAnswer() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(1.0), OptionalDouble.empty(),
                        OptionalDouble.empty()))
                .getMessage().startsWith("the three site cooling figures come from the same rooms"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(1.0), OptionalDouble.of(2.0),
                        OptionalDouble.empty()))
                .getMessage().startsWith("the three site cooling figures come from the same rooms"));
        assertThrows(NullPointerException.class,
                () -> new SiteCoolingSnapshot(null, OptionalDouble.empty(), OptionalDouble.empty()));
    }

    @Test
    void shouldRefuseTotalsThatAreNotCapacitiesOrAFractionTheyDoNotSupport() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(-1.0), OptionalDouble.of(2.0),
                        OptionalDouble.of(-0.5)))
                .getMessage().startsWith("usedCoolingCapacityWatts must be finite and >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(1.0),
                        OptionalDouble.of(Double.POSITIVE_INFINITY), OptionalDouble.of(0.0)))
                .getMessage().startsWith("availableCoolingCapacityWatts must be finite and >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(5.0), OptionalDouble.of(2.0),
                        OptionalDouble.of(2.5)))
                .getMessage().startsWith("usedCoolingCapacityWatts must not exceed"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(1.0), OptionalDouble.of(4.0),
                        OptionalDouble.of(0.9)))
                .getMessage().startsWith("coolingCapacityUtilization must equal"));
        // A fraction invented where there was no capacity to divide by.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteCoolingSnapshot(OptionalDouble.of(0.0), OptionalDouble.of(0.0),
                        OptionalDouble.of(1.0)))
                .getMessage().startsWith("coolingCapacityUtilization must equal"));
    }

    /** The three figures as raw bits, so two runs compare exactly. */
    private static String dump(SiteCoolingSnapshot site) {
        return bits(site.usedCoolingCapacityWatts()) + ' '
                + bits(site.availableCoolingCapacityWatts()) + ' '
                + bits(site.coolingCapacityUtilization());
    }

    private static String bits(OptionalDouble value) {
        return value.isEmpty() ? "empty"
                : Long.toHexString(Double.doubleToRawLongBits(value.orElseThrow()));
    }
}

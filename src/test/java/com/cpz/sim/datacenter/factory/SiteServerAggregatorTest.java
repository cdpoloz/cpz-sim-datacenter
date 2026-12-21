package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.RACK_LOCATION;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_01;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_02;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.ROOM_03;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.room;
import static com.cpz.sim.datacenter.factory.SiteAggregateFixtures.site;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server-population contract of {@link SiteServerAggregator} and {@link SiteServerSnapshot}.
 *
 * <p>The expected averages are the ones the stage states outright — {@code 68000 / 1100} and
 * {@code 820 / 1100} — written as that arithmetic and never as a second call to the code under
 * test.
 *
 * @author CPZ
 */
class SiteServerAggregatorTest {

    // --------------------------------------------------------------- counting

    @Test
    void shouldWeighBothAveragesByTheOnlineServersOfEachRoom() {
        DatacenterSimulationStepSnapshot busy = room().servers(1_000, 1_000, 60.0, 0.8).build();
        DatacenterSimulationStepSnapshot hot = room().servers(100, 100, 80.0, 0.2).build();

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, busy, ROOM_02, hot));

        assertEquals(1_100L, site.installedServerCount());
        assertEquals(1_100L, site.onlineServerCount());
        assertEquals(0L, site.offlineServerCount());
        assertEquals(68_000.0 / 1_100.0, site.averageOnlineServerTemperatureCelsius());
        assertEquals(820.0 / 1_100.0, site.totalItUtilization());
        assertTrue(site.hasOnlineServers());
    }

    @Test
    void shouldLeaveBothAveragesUntouchedByARoomWithNothingOnline() {
        DatacenterSimulationStepSnapshot busy = room().servers(1_000, 1_000, 60.0, 0.8).build();
        DatacenterSimulationStepSnapshot hot = room().servers(100, 100, 80.0, 0.2).build();
        // Forty installed servers, none of them running, in a room kept at a very different ambient.
        DatacenterSimulationStepSnapshot dark = room().servers(40, 0, Double.NaN, Double.NaN)
                .ambient(35.0).build();

        // What that room actually publishes, which is why leaving it out has to be deliberate.
        assertEquals(35.0, dark.operationalSnapshot().averageOnlineServerTemperatureCelsius());
        assertTrue(Double.isNaN(dark.operationalSnapshot().totalItUtilization()));

        SiteServerSnapshot without = SiteServerAggregator.aggregate(site(ROOM_01, busy, ROOM_02, hot));
        SiteServerSnapshot with = SiteServerAggregator.aggregate(
                site(ROOM_01, busy, ROOM_02, hot, ROOM_03, dark));

        // The averages do not move at all: not by the ambient air, and not into NaN.
        assertEquals(68_000.0 / 1_100.0, with.averageOnlineServerTemperatureCelsius());
        assertEquals(820.0 / 1_100.0, with.totalItUtilization());
        assertEquals(without.averageOnlineServerTemperatureCelsius(),
                with.averageOnlineServerTemperatureCelsius());
        assertEquals(without.totalItUtilization(), with.totalItUtilization());
        // The counters do move.
        assertEquals(1_140L, with.installedServerCount());
        assertEquals(1_100L, with.onlineServerCount());
        assertEquals(40L, with.offlineServerCount());
    }

    @Test
    void shouldCountRacksOnceAndNeverTheirColumnOrGroupView() {
        // The same twelve servers, published as a rack, as a column and as a server group.
        DatacenterSimulationStepSnapshot mirrored = room().servers(12, 9, 50.0, 0.4)
                .alsoAsColumnAndGroup().build();

        assertEquals(1, mirrored.operationalSnapshot().rackCount());
        assertEquals(1, mirrored.operationalSnapshot().columnCount());
        assertEquals(1, mirrored.operationalSnapshot().serverGroupCount());

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, mirrored));

        assertEquals(12L, site.installedServerCount(), "twelve servers, not thirty-six");
        assertEquals(9L, site.onlineServerCount(), "nine online, not twenty-seven");
        assertEquals(3L, site.offlineServerCount());
        assertEquals(50.0, site.averageOnlineServerTemperatureCelsius());
        assertEquals(0.4, site.totalItUtilization());
    }

    @Test
    void shouldKeepRoomsApartWhenTheyRepeatTheSameRackLocation() {
        DatacenterSimulationStepSnapshot first = room().servers(10, 10, 40.0, 0.5).build();
        DatacenterSimulationStepSnapshot second = room().servers(30, 30, 60.0, 0.5).build();

        // Both rooms really do use the same column and rack codes.
        assertTrue(first.operationalSnapshot().findRack(RACK_LOCATION).isPresent());
        assertTrue(second.operationalSnapshot().findRack(RACK_LOCATION).isPresent());

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, first, ROOM_02, second));

        assertEquals(40L, site.installedServerCount(), "two racks, not one deduplicated by location");
        assertEquals(40L, site.onlineServerCount());
        assertEquals((40.0 * 10 + 60.0 * 30) / 40.0, site.averageOnlineServerTemperatureCelsius());
        assertEquals(0.5, site.totalItUtilization());
    }

    // --------------------------------------------------------------- averages

    @Test
    void shouldHaveNoAveragesAtAllWhenNothingIsOnlineAnywhere() {
        DatacenterSimulationStepSnapshot first = room().servers(10, 0, Double.NaN, Double.NaN)
                .ambient(21.0).build();
        DatacenterSimulationStepSnapshot second = room().servers(5, 0, Double.NaN, Double.NaN)
                .ambient(30.0).build();

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, first, ROOM_02, second));

        assertEquals(15L, site.installedServerCount());
        assertEquals(0L, site.onlineServerCount());
        assertEquals(15L, site.offlineServerCount());
        assertTrue(Double.isNaN(site.averageOnlineServerTemperatureCelsius()));
        assertTrue(Double.isNaN(site.totalItUtilization()));
        assertFalse(site.hasOnlineServers());
    }

    @Test
    void shouldHaveNoAveragesWithASingleRoomThatHasNothingOnlineEither() {
        // The room reports its ambient air as its own average. The site does not repeat that.
        DatacenterSimulationStepSnapshot only = room().servers(7, 0, Double.NaN, Double.NaN)
                .ambient(26.5).build();
        assertEquals(26.5, only.operationalSnapshot().averageOnlineServerTemperatureCelsius());

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, only));

        assertEquals(7L, site.installedServerCount());
        assertEquals(0L, site.onlineServerCount());
        assertEquals(7L, site.offlineServerCount());
        assertTrue(Double.isNaN(site.averageOnlineServerTemperatureCelsius()));
        assertTrue(Double.isNaN(site.totalItUtilization()));
    }

    @Test
    void shouldTakeTheAveragesOfASingleRoomAsTheyAre() {
        DatacenterSimulationStepSnapshot only = room().servers(8, 3, 47.5, 0.625).build();

        SiteServerSnapshot site = SiteServerAggregator.aggregate(site(ROOM_01, only));

        assertEquals(8L, site.installedServerCount());
        assertEquals(3L, site.onlineServerCount());
        assertEquals(5L, site.offlineServerCount());
        assertEquals(47.5, site.averageOnlineServerTemperatureCelsius());
        assertEquals(0.625, site.totalItUtilization());
    }

    @Test
    void shouldAcceptUtilizationAtBothEndsOfItsRange() {
        DatacenterSimulationStepSnapshot resting = room().servers(100, 100, 30.0, 0.0).build();
        DatacenterSimulationStepSnapshot saturated = room().servers(300, 300, 70.0, 1.0).build();

        assertEquals(0.0, SiteServerAggregator.aggregate(site(ROOM_01, resting)).totalItUtilization());
        assertEquals(1.0, SiteServerAggregator.aggregate(site(ROOM_01, saturated)).totalItUtilization());

        SiteServerSnapshot mixed = SiteServerAggregator.aggregate(
                site(ROOM_01, resting, ROOM_02, saturated));
        assertEquals((0.0 * 100 + 1.0 * 300) / 400.0, mixed.totalItUtilization());
        assertEquals(0.75, mixed.totalItUtilization());
        assertEquals((30.0 * 100 + 70.0 * 300) / 400.0, mixed.averageOnlineServerTemperatureCelsius());
    }

    @Test
    void shouldAggregateNeitherAirTemperatureNorAnyExtreme() {
        // One scorching room with a single online server, one mild room with many.
        DatacenterSimulationStepSnapshot scorching = room().servers(1, 1, 90.0, 0.9)
                .ambient(45.0).build();
        DatacenterSimulationStepSnapshot mild = room().servers(99, 99, 40.0, 0.1)
                .ambient(18.0).build();

        SiteServerSnapshot site = SiteServerAggregator.aggregate(
                site(ROOM_01, scorching, ROOM_02, mild));

        double expected = (90.0 * 1 + 40.0 * 99) / 100.0;
        assertEquals(expected, site.averageOnlineServerTemperatureCelsius());
        assertEquals(40.5, site.averageOnlineServerTemperatureCelsius());
        assertTrue(site.averageOnlineServerTemperatureCelsius() < 90.0,
                "the hottest room is not the site's temperature");
        assertTrue(site.averageOnlineServerTemperatureCelsius() > 18.0,
                "and neither is anybody's ambient air");
    }

    // -------------------------------------------------- precision of the means

    @Test
    void shouldKeepThePrecisionPlainAdditionWouldThrowAwayInBothWeightedMeans() {
        // One server at 1.0, two at 1e-16. Each 1e-16 is below half an ulp of 1.0, so added plainly
        // both vanish and the weighted sum stays a flat 1.0; kept, together they are worth an ulp.
        double epsilon = 1.0e-16;
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().servers(1, 1, 1.0, 1.0).build(),
                ROOM_02, room().servers(1, 1, epsilon, epsilon).build(),
                ROOM_03, room().servers(1, 1, epsilon, epsilon).build());

        SiteServerSnapshot site = SiteServerAggregator.aggregate(rooms);

        assertEquals(3L, site.onlineServerCount());
        assertEquals(Math.nextUp(1.0) / 3.0, site.averageOnlineServerTemperatureCelsius());
        assertEquals(Math.nextUp(1.0) / 3.0, site.totalItUtilization());
        // What plain addition would have produced, so the assertions above are not vacuous.
        assertEquals(1.0, 1.0 + epsilon + epsilon);
        assertTrue(Math.nextUp(1.0) / 3.0 != 1.0 / 3.0,
                "the compensated mean really does differ from the naive one");
    }

    @Test
    void shouldNotLetTheDeclarationOrderChangeEitherWeightedMean() {
        double epsilon = 1.0e-16;
        DatacenterSimulationStepSnapshot one = room().servers(1, 1, 1.0, 1.0).build();
        DatacenterSimulationStepSnapshot small = room().servers(1, 1, epsilon, epsilon).build();
        DatacenterSimulationStepSnapshot other = room().servers(1, 1, epsilon, epsilon).build();

        List<Map<RoomCode, DatacenterSimulationStepSnapshot>> permutations = List.of(
                site(ROOM_01, one, ROOM_02, small, ROOM_03, other),
                site(ROOM_01, small, ROOM_02, one, ROOM_03, other),
                site(ROOM_01, small, ROOM_02, other, ROOM_03, one));

        for (Map<RoomCode, DatacenterSimulationStepSnapshot> rooms : permutations) {
            SiteServerSnapshot site = SiteServerAggregator.aggregate(rooms);
            assertEquals(Math.nextUp(1.0) / 3.0, site.averageOnlineServerTemperatureCelsius());
            assertEquals(Math.nextUp(1.0) / 3.0, site.totalItUtilization());
        }
    }

    @Test
    void shouldReproduceBothMeansBitForBitAcrossRepeatedRuns() {
        // Weights and figures chosen so neither mean is exactly representable.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().servers(7, 7, 41.3, 0.37).build(),
                ROOM_02, room().servers(13, 11, 53.9, 0.71).build(),
                ROOM_03, room().servers(101, 97, 29.1, 0.13).build());

        SiteServerSnapshot first = SiteServerAggregator.aggregate(rooms);
        long temperatureBits = Double.doubleToRawLongBits(first.averageOnlineServerTemperatureCelsius());
        long utilizationBits = Double.doubleToRawLongBits(first.totalItUtilization());

        for (int run = 0; run < 16; run++) {
            SiteServerSnapshot again = SiteServerAggregator.aggregate(rooms);
            assertEquals(temperatureBits,
                    Double.doubleToRawLongBits(again.averageOnlineServerTemperatureCelsius()),
                    "run " + run + " must agree bit for bit");
            assertEquals(utilizationBits,
                    Double.doubleToRawLongBits(again.totalItUtilization()),
                    "run " + run + " must agree bit for bit");
        }
    }

    @Test
    void shouldKeepCountersExactWhileTheMeansAreCompensated() {
        // Compensation belongs to the means. The counters are long arithmetic and stay exact.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().servers(1_000_003, 999_983, 44.4, 0.44).build(),
                ROOM_02, room().servers(2_000_011, 1_999_993, 55.5, 0.55).build());

        SiteServerSnapshot site = SiteServerAggregator.aggregate(rooms);

        assertEquals(3_000_014L, site.installedServerCount());
        assertEquals(2_999_976L, site.onlineServerCount());
        assertEquals(38L, site.offlineServerCount());
    }

    @Test
    void shouldRefuseAWeightedMeanThatOverflowsInsteadOfCallingItAbsent() {
        // A finite temperature that no longer fits once multiplied by the room's online servers.
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().servers(4, 4, 1.0e308, 0.5).build());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteServerAggregator.aggregate(rooms))
                .getMessage().startsWith("room 'ROOM-01' overflows its averageOnlineServerTemperatureCelsius"));

        // And across rooms, where the overflow belongs to the sum rather than to one contribution.
        Map<RoomCode, DatacenterSimulationStepSnapshot> many = site(
                ROOM_01, room().servers(1, 1, 1.0e308, 0.5).build(),
                ROOM_02, room().servers(1, 1, 1.0e308, 0.5).build());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SiteServerAggregator.aggregate(many))
                .getMessage().startsWith("averageOnlineServerTemperatureCelsius must be finite when"),
                "an overflowed mean is refused, never reported as nothing being online");
    }

    @Test
    void shouldReturnTheSameResultForTheSameInput() {
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = site(
                ROOM_01, room().servers(7, 3, 41.0, 0.3).build(),
                ROOM_02, room().servers(11, 5, 53.0, 0.7).build());

        assertEquals(SiteServerAggregator.aggregate(rooms), SiteServerAggregator.aggregate(rooms));
    }

    // -------------------------------------------------------- refused captures

    @Test
    void shouldRefuseAMapThatIsNullOrEmptyOrHoldsNothing() {
        assertEquals("capturesByRoom cannot be null", assertThrows(NullPointerException.class,
                () -> SiteServerAggregator.aggregate(null)).getMessage());
        assertEquals("capturesByRoom cannot be empty", assertThrows(IllegalArgumentException.class,
                () -> SiteServerAggregator.aggregate(Map.of())).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullKey = new HashMap<>();
        nullKey.put(null, room().build());
        assertEquals("capturesByRoom cannot contain a null room code",
                assertThrows(NullPointerException.class,
                        () -> SiteServerAggregator.aggregate(nullKey)).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullValue = new HashMap<>();
        nullValue.put(ROOM_01, null);
        assertEquals("capturesByRoom['ROOM-01'] cannot be null",
                assertThrows(NullPointerException.class,
                        () -> SiteServerAggregator.aggregate(nullValue)).getMessage());
    }

    @Test
    void shouldRefuseARoomThatCountsMoreOnlineServersThanItHasInstalled() {
        // No rack can be built this way, so the room is refused where it can be refused: the rack
        // itself. The aggregator keeps its own check rather than relying on that from a distance.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> room().servers(3, 9, 40.0, 0.5).build())
                .getMessage().startsWith("onlineServerCount must be between 0 and installedServerCount"));
    }

    // ------------------------------------------------- the snapshot's own gate

    @Test
    void shouldRefuseCountersThatAreNegativeOrDisagreeWithEachOther() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(-1L, 0L, -1L, Double.NaN, Double.NaN))
                .getMessage().startsWith("installedServerCount must be >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, -1L, 11L, Double.NaN, Double.NaN))
                .getMessage().startsWith("onlineServerCount must be >= 0"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 11L, -1L, 40.0, 0.5))
                .getMessage().startsWith("onlineServerCount must not exceed installedServerCount"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 4L, 5L, 40.0, 0.5))
                .getMessage().startsWith("offlineServerCount must equal installedServerCount minus"));
    }

    @Test
    void shouldRefuseAnAverageTheCountersDoNotSupport() {
        // An average invented where nothing is running.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 0L, 10L, 24.0, Double.NaN))
                .getMessage().startsWith("averageOnlineServerTemperatureCelsius must be NaN when"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 0L, 10L, Double.NaN, 0.0))
                .getMessage().startsWith("totalItUtilization must be NaN when no server is online"));
        // An average missing, or overflowed, where servers are running.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 10L, 0L, Double.NaN, 0.5))
                .getMessage().startsWith("averageOnlineServerTemperatureCelsius must be finite when"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 10L, 0L, Double.POSITIVE_INFINITY, 0.5))
                .getMessage().startsWith("averageOnlineServerTemperatureCelsius must be finite when"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 10L, 0L, 40.0, Double.NaN))
                .getMessage().startsWith("totalItUtilization must be finite and between 0 and 1"));
    }

    @Test
    void shouldRefuseAUtilizationThatIsNotAFraction() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 10L, 0L, 40.0, -0.001))
                .getMessage().startsWith("totalItUtilization must be finite and between 0 and 1"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new SiteServerSnapshot(10L, 10L, 0L, 40.0, 1.001))
                .getMessage().startsWith("totalItUtilization must be finite and between 0 and 1"));
        // And accepts both ends of the range.
        assertEquals(0.0, new SiteServerSnapshot(10L, 10L, 0L, 40.0, 0.0).totalItUtilization());
        assertEquals(1.0, new SiteServerSnapshot(10L, 10L, 0L, 40.0, 1.0).totalItUtilization());
    }

    @Test
    void shouldCountInLongAcrossTheWholeRangeOfTheCounters() {
        // The counters are long because a site adds up rooms that each count in int. Nothing that
        // can be built out of int racks reaches here, so the range is exercised where it can be.
        SiteServerSnapshot huge = new SiteServerSnapshot(
                Long.MAX_VALUE, Long.MAX_VALUE - 1L, 1L, 55.0, 0.5);
        assertEquals(Long.MAX_VALUE, huge.installedServerCount());
        assertEquals(Long.MAX_VALUE - 1L, huge.onlineServerCount());
        assertEquals(1L, huge.offlineServerCount());

        long beyondInt = (long) Integer.MAX_VALUE + 1L;
        SiteServerSnapshot wide = new SiteServerSnapshot(beyondInt, beyondInt, 0L, 55.0, 0.5);
        assertEquals(beyondInt, wide.installedServerCount());
        assertTrue(wide.installedServerCount() > Integer.MAX_VALUE, "and really is past an int");
    }

    @Test
    void shouldReportAnOverflowRatherThanWrapIt() {
        // Math.addExact is unreachable from int racks; this pins the behaviour it is there for.
        assertThrows(ArithmeticException.class, () -> Math.addExact(Long.MAX_VALUE, 1L));
        assertSame(ArithmeticException.class,
                assertThrows(ArithmeticException.class,
                        () -> Math.addExact(Long.MAX_VALUE, Long.MAX_VALUE)).getClass());
    }
}

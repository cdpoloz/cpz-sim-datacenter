package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ColumnOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two windows: what they keep, what they drop, and what they will not pretend to know.
 *
 * @author CPZ
 */
class SiteHistoryStoreTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration MINUTE = SiteAggregateFixtures.MINUTE;
    private static final RoomCode ROOM_01 = SiteAggregateFixtures.ROOM_01;
    private static final RoomCode ROOM_02 = SiteAggregateFixtures.ROOM_02;

    // The policy

    @Test
    void defaultsToAnHourOfDetailAndAYearOfMetrics() {
        SiteHistoryPolicy policy = SiteHistoryPolicy.defaults();

        assertEquals(60, policy.fullWindowTicks());
        assertEquals(525_600, policy.reducedWindowTicks());
        assertTrue(policy.retainsAnything());
        assertTrue(policy.retainsFullSnapshots());
        assertFalse(SiteHistoryPolicy.none().retainsAnything());
        assertFalse(SiteHistoryPolicy.none().retainsFullSnapshots());
        assertFalse(new SiteHistoryPolicy(0, 100).retainsFullSnapshots());
    }

    @Test
    void refusesAReducedWindowThatWouldLeaveAHoleAndAnyNegativeOne() {
        IllegalArgumentException hole = assertThrows(IllegalArgumentException.class,
                () -> new SiteHistoryPolicy(60, 10));
        assertTrue(hole.getMessage().contains("hole"));
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryPolicy(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryPolicy(0, -1));
        assertEquals(new SiteHistoryPolicy(10, 10), new SiteHistoryPolicy(10, 10));
    }

    @Test
    void refusesAnIntervalThatIsNotAnOrderedPairOfRealTicks() {
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryQuery(0L, 5L, 10));
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryQuery(-1L, 5L, 10));
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryQuery(6L, 5L, 10));
        assertThrows(IllegalArgumentException.class, () -> new SiteHistoryQuery(1L, 5L, 0));
        assertEquals(5L, SiteHistoryQuery.between(1L, 5L).tickCount());
        assertEquals(1L, SiteHistoryQuery.at(7L).tickCount());
        assertThrows(IllegalArgumentException.class,
                () -> SiteHistoryQuery.between(2L, 5L).continuingFrom(1L));
        assertThrows(IllegalArgumentException.class,
                () -> SiteHistoryQuery.between(2L, 5L).continuingFrom(6L));
        assertEquals(new SiteHistoryQuery(4L, 5L, SiteHistoryQuery.DEFAULT_MAX_SAMPLES),
                SiteHistoryQuery.between(2L, 5L).continuingFrom(4L));
    }

    // Recording in two moves

    @Test
    void changesNothingVisibleUntilTheEntryIsCommitted() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(4, 8));

        SiteSeriesPoint point = fixture.store.prepare(fixture.snapshot(1L));

        assertTrue(fixture.store.hasPrepared());
        assertEquals(0L, fixture.store.lastRecordedTickIndex());
        assertEquals(0, fixture.store.reducedSize());
        assertEquals(0, fixture.store.fullSize());
        assertTrue(fixture.store.findPoint(1L).isEmpty());
        assertTrue(fixture.store.siteSeries(SiteHistoryQuery.at(1L)).isEmpty());

        assertEquals(1L, fixture.store.commit());

        assertFalse(fixture.store.hasPrepared());
        assertEquals(1, fixture.store.reducedSize());
        assertEquals(1, fixture.store.fullSize());
        assertSame(point, fixture.store.findPoint(1L).orElseThrow());
    }

    @Test
    void sharesTheVeryPublicationItWasGivenInsteadOfCopyingIt() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(4, 8));
        DatacenterSiteSnapshot published = fixture.snapshot(1L);

        fixture.store.prepare(published);
        fixture.store.commit();

        assertSame(published, fixture.store.findSnapshot(1L).orElseThrow());
        assertSame(published.operational(),
                fixture.store.findSnapshot(1L).orElseThrow().operational());
    }

    @Test
    void keepsEvenTheEntriesItWouldHaveEvictedWhenARecordIsRefused() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(2, 2));
        fixture.record(1L);
        fixture.record(2L);
        SiteSeriesPoint oldest = fixture.store.findPoint(1L).orElseThrow();

        // Two rooms in the publication where the run declares one: the projection refuses it.
        DatacenterSiteDefinition other = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteSnapshot foreign = DatacenterSiteSnapshot.of(other,
                SiteAggregateFixtures.minuteTick(3L),
                SiteAggregateFixtures.site(ROOM_01, fixture.capture(3L), ROOM_02, fixture.capture(3L)));
        assertThrows(IllegalArgumentException.class, () -> fixture.store.prepare(foreign));

        assertEquals(2L, fixture.store.lastRecordedTickIndex());
        assertEquals(2, fixture.store.reducedSize());
        assertSame(oldest, fixture.store.findPoint(1L).orElseThrow());
        assertFalse(fixture.store.hasPrepared());
    }

    @Test
    void refusesADuplicateATickThatGoesBackAndASecondPreparation() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(4, 8));
        fixture.record(1L);
        fixture.record(2L);

        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> fixture.store.prepare(fixture.snapshot(2L)));
        assertTrue(duplicate.getMessage().contains("only moves forward"));
        assertThrows(IllegalArgumentException.class, () -> fixture.store.prepare(fixture.snapshot(1L)));

        fixture.store.prepare(fixture.snapshot(3L));
        IllegalStateException twice = assertThrows(IllegalStateException.class,
                () -> fixture.store.prepare(fixture.snapshot(4L)));
        assertTrue(twice.getMessage().contains("already"));
        assertTrue(fixture.store.discardPrepared());
        assertFalse(fixture.store.discardPrepared());
        assertEquals(2, fixture.store.reducedSize());
        assertThrows(IllegalStateException.class, fixture.store::commit);
    }

    @Test
    void refusesAPublicationOfAnotherRun() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(4, 8));
        DatacenterSiteDefinition twoRooms = SiteAggregateFixtures.siteDefinition(ROOM_01, ROOM_02);
        DatacenterSiteSnapshot foreign = DatacenterSiteSnapshot.of(twoRooms,
                SiteAggregateFixtures.minuteTick(1L),
                SiteAggregateFixtures.site(ROOM_01, fixture.capture(1L), ROOM_02, fixture.capture(1L)));

        assertThrows(IllegalArgumentException.class, () -> fixture.store.prepare(foreign));
        assertEquals(0, fixture.store.reducedSize());
    }

    // Rotation

    @Test
    void holdsExactlyItsBoundAndRotatesOverAndOver() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(3, 5));

        for (long tick = 1L; tick <= 5L; tick++) {
            fixture.record(tick);
            assertEquals((int) Math.min(tick, 5L), fixture.store.reducedSize());
            assertEquals((int) Math.min(tick, 3L), fixture.store.fullSize());
        }
        assertEquals(1L, fixture.store.oldestReducedTickIndex().orElseThrow());
        assertEquals(3L, fixture.store.oldestFullTickIndex().orElseThrow());

        // Four more laps of the smaller ring and one of the larger one.
        for (long tick = 6L; tick <= 23L; tick++) fixture.record(tick);

        assertEquals(5, fixture.store.reducedSize());
        assertEquals(3, fixture.store.fullSize());
        assertEquals(19L, fixture.store.oldestReducedTickIndex().orElseThrow());
        assertEquals(21L, fixture.store.oldestFullTickIndex().orElseThrow());
        assertEquals(23L, fixture.store.lastRecordedTickIndex());
        assertTrue(fixture.store.findPoint(18L).isEmpty());
        assertEquals(19L, fixture.store.findPoint(19L).orElseThrow().tickIndex());
        assertTrue(fixture.store.findSnapshot(20L).isEmpty());
        assertEquals(21L, fixture.store.findSnapshot(21L).orElseThrow().tick().index());
    }

    @Test
    void keepsNothingAtAllWhenThePolicySaysSo() {
        Fixture fixture = new Fixture(SiteHistoryPolicy.none());

        for (long tick = 1L; tick <= 10L; tick++) fixture.record(tick);

        assertEquals(0, fixture.store.reducedSize());
        assertEquals(0, fixture.store.fullSize());
        assertEquals(10L, fixture.store.lastRecordedTickIndex());
        assertTrue(fixture.store.oldestReducedTickIndex().isEmpty());
        SiteHistoryPage<SiteOperationalRow> page =
                fixture.store.siteSeries(SiteHistoryQuery.between(1L, 10L));
        assertTrue(page.isEmpty());
        assertTrue(page.windowIsEmpty());
        assertTrue(page.outOfRetention());
    }

    @Test
    void keepsTheReducedSeriesOverTheTicksTheDetailHasAlreadyDropped() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(3, 20));
        for (long tick = 1L; tick <= 12L; tick++) fixture.record(tick);

        SiteHistoryPage<SiteOperationalRow> reduced =
                fixture.store.siteSeries(SiteHistoryQuery.between(1L, 12L));
        SiteHistoryPage<RackOperationalSnapshot> detailed = fixture.store.rackSeries(ROOM_01,
                SiteAggregateFixtures.RACK_LOCATION, SiteHistoryQuery.between(1L, 12L));

        assertEquals(12, reduced.samples().size());
        assertFalse(reduced.outOfRetention());
        // The same interval at rack level only reaches as far back as the full window.
        assertEquals(3, detailed.samples().size());
        assertEquals(List.of(10L, 11L, 12L),
                detailed.samples().stream().map(SiteHistorySample::tickIndex).toList());
        assertTrue(detailed.outOfRetention());
        assertEquals(10L, detailed.oldestRetainedTickIndex());
        assertEquals(SiteHistoryDetail.RACK, detailed.detail());
        assertTrue(detailed.subjectKnown());
    }

    // Queries

    @Test
    void answersTheSiteRoomAndAisleSeriesFromTheReducedWindow() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(2, 10));
        for (long tick = 1L; tick <= 6L; tick++) fixture.record(tick);

        SiteHistoryPage<SiteOperationalRow> site =
                fixture.store.siteSeries(SiteHistoryQuery.between(2L, 4L));
        SiteHistoryPage<RoomOperationalRow> room =
                fixture.store.roomSeries(ROOM_01, SiteHistoryQuery.between(2L, 4L));
        SiteHistoryPage<AisleOperationalRow> aisle =
                fixture.store.aisleSeries(ROOM_01, "HA01", SiteHistoryQuery.between(2L, 4L));

        assertEquals(List.of(2L, 3L, 4L),
                site.samples().stream().map(SiteHistorySample::tickIndex).toList());
        assertEquals(SiteHistoryDetail.SITE, site.detail());
        assertTrue(site.complete());
        // The fixture gives tick t an IT power of 100 x t, so a series is easy to read back.
        assertEquals(200.0, site.samples().get(0).value().currentItPowerWatts());
        assertEquals(400.0, site.samples().get(2).value().currentItPowerWatts());
        assertEquals(120.0, site.samples().get(0).elapsedSeconds());
        assertEquals(3, room.samples().size());
        assertEquals(ROOM_01, room.samples().get(0).value().roomCode());
        assertEquals(3, aisle.samples().size());
        assertEquals("HA01", aisle.samples().get(0).value().aisleCode());
        assertEquals(SiteHistoryDetail.AISLE, aisle.detail());
    }

    @Test
    void answersTheColumnRackAndServerSeriesFromTheRetainedPublications() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(5, 10));
        for (long tick = 1L; tick <= 4L; tick++) fixture.record(tick);

        SiteHistoryPage<ColumnOperationalSnapshot> column =
                fixture.store.columnSeries(ROOM_01, "C01", SiteHistoryQuery.between(1L, 4L));
        SiteHistoryPage<RackOperationalSnapshot> rack = fixture.store.rackSeries(ROOM_01,
                SiteAggregateFixtures.RACK_LOCATION, SiteHistoryQuery.between(1L, 4L));

        assertEquals(4, column.samples().size());
        assertEquals(SiteHistoryDetail.COLUMN, column.detail());
        assertEquals("C01", column.samples().get(0).value().columnCode());
        assertEquals(4, rack.samples().size());
        assertEquals(SiteAggregateFixtures.RACK_LOCATION, rack.samples().get(0).value().location());
        assertEquals(400.0, rack.samples().get(3).value().currentPowerWatts());
        assertTrue(rack.complete());
    }

    @Test
    void tellsAnUnknownSubjectFromOneWhoseTicksAreGone() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(2, 10));
        for (long tick = 1L; tick <= 8L; tick++) fixture.record(tick);

        SiteHistoryPage<RoomOperationalRow> ghostRoom =
                fixture.store.roomSeries(new RoomCode("ROOM-GHOST"), SiteHistoryQuery.between(1L, 8L));
        SiteHistoryPage<AisleOperationalRow> ghostAisle =
                fixture.store.aisleSeries(ROOM_01, "HA99", SiteHistoryQuery.between(1L, 8L));
        SiteHistoryPage<RackOperationalSnapshot> ghostRack = fixture.store.rackSeries(ROOM_01,
                new RackLocation("C99", new RackCode("R99")), SiteHistoryQuery.between(7L, 8L));
        SiteHistoryPage<RackOperationalSnapshot> goneRack = fixture.store.rackSeries(ROOM_01,
                SiteAggregateFixtures.RACK_LOCATION, SiteHistoryQuery.between(1L, 2L));

        assertFalse(ghostRoom.subjectKnown());
        assertTrue(ghostRoom.isEmpty());
        assertFalse(ghostAisle.subjectKnown());
        assertFalse(ghostRack.subjectKnown());
        // Known rack, retained window starts later: this is retention, not ignorance.
        assertTrue(goneRack.subjectKnown());
        assertTrue(goneRack.isEmpty());
        assertTrue(goneRack.outOfRetention());
        assertEquals(7L, goneRack.oldestRetainedTickIndex());
        assertEquals(8L, goneRack.newestRetainedTickIndex());
    }

    @Test
    void saysWhenAnIntervalReachesPastWhatHasHappened() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(4, 8));
        for (long tick = 1L; tick <= 3L; tick++) fixture.record(tick);

        SiteHistoryPage<SiteOperationalRow> page =
                fixture.store.siteSeries(SiteHistoryQuery.between(2L, 9L));

        assertEquals(2, page.samples().size());
        assertTrue(page.beyondLastRecorded());
        assertFalse(page.outOfRetention());
        assertFalse(page.complete());
        assertTrue(page.nextTickIndex().isEmpty());
    }

    @Test
    void answersAWideIntervalOnePageAtATime() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(0, 50));
        for (long tick = 1L; tick <= 40L; tick++) fixture.record(tick);

        List<Long> seen = new ArrayList<>();
        SiteHistoryQuery query = new SiteHistoryQuery(1L, 40L, 7);
        int pages = 0;
        while (true) {
            SiteHistoryPage<SiteOperationalRow> page = fixture.store.siteSeries(query);
            page.samples().forEach(sample -> seen.add(sample.tickIndex()));
            pages++;
            assertTrue(page.samples().size() <= 7);
            if (page.nextTickIndex().isEmpty()) break;
            query = query.continuingFrom(page.nextTickIndex().orElseThrow());
        }

        assertEquals(6, pages);
        assertEquals(40, seen.size());
        assertEquals(1L, seen.get(0));
        assertEquals(40L, seen.get(39));
    }

    @Test
    void leavesTheStoreExactlyAsItWasAfterAnyNumberOfQueries() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(3, 6));
        for (long tick = 1L; tick <= 6L; tick++) fixture.record(tick);
        SiteSeriesPoint before = fixture.store.findPoint(3L).orElseThrow();

        for (int round = 0; round < 5; round++) {
            fixture.store.siteSeries(SiteHistoryQuery.between(1L, 6L));
            fixture.store.roomSeries(ROOM_01, SiteHistoryQuery.between(1L, 6L));
            fixture.store.aisleSeries(ROOM_01, "HA01", SiteHistoryQuery.between(1L, 6L));
            fixture.store.rackSeries(ROOM_01, SiteAggregateFixtures.RACK_LOCATION,
                    SiteHistoryQuery.between(1L, 6L));
            fixture.store.columnSeries(ROOM_01, "C01", SiteHistoryQuery.between(1L, 6L));
        }

        assertEquals(6, fixture.store.reducedSize());
        assertEquals(3, fixture.store.fullSize());
        assertEquals(6L, fixture.store.lastRecordedTickIndex());
        assertSame(before, fixture.store.findPoint(3L).orElseThrow());
        assertFalse(fixture.store.hasPrepared());
    }

    // Memory

    @Test
    void holdsNoPublicationInsideTheReducedSeries() {
        List<String> shape = new ArrayList<>();
        for (RecordComponent component : SiteSeriesPoint.class.getRecordComponents())
            shape.add(component.getName() + ": " + component.getGenericType().getTypeName()
                    .replace("com.cpz.sim.datacenter.factory.", ""));

        // Pinned on purpose: a point is an identity, a tick and three kinds of row. The day a
        // capture, a session or a model is added to it, this list changes and this test fails.
        assertEquals(List.of(
                        "identity: SiteSeriesIdentity",
                        "tickIndex: long",
                        "site: SiteOperationalRow",
                        "rooms: java.util.List<RoomOperationalRow>",
                        "aisles: java.util.List<AisleOperationalRow>"),
                shape);
        for (RecordComponent component : SiteSeriesPoint.class.getRecordComponents())
            assertFalse(component.getGenericType().getTypeName().contains("Snapshot"),
                    "SiteSeriesPoint." + component.getName() + " reaches a capture");
    }

    @Test
    void letsAnEvictedPublicationGoWhileItsReducedPointStays() throws InterruptedException {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(2, 20));
        fixture.record(1L);
        WeakReference<DatacenterSiteSnapshot> evicted =
                new WeakReference<>(fixture.store.findSnapshot(1L).orElseThrow());
        for (long tick = 2L; tick <= 8L; tick++) fixture.record(tick);

        assertTrue(fixture.store.findSnapshot(1L).isEmpty());
        assertTrue(fixture.store.findPoint(1L).isPresent());
        assertTrue(collected(evicted), "the evicted publication is still reachable from the store");
        // The reduced point of the same tick is untouched by that collection.
        assertEquals(1L, fixture.store.findPoint(1L).orElseThrow().tickIndex());
        assertEquals(100.0, fixture.store.findPoint(1L).orElseThrow().site().currentItPowerWatts());
    }

    @Test
    void letsAnEvictedPointGoAndKeepsOneSomebodyElseIsHolding() throws InterruptedException {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(0, 3));
        fixture.record(1L);
        fixture.record(2L);
        SiteSeriesPoint held = fixture.store.findPoint(2L).orElseThrow();
        WeakReference<SiteSeriesPoint> dropped =
                new WeakReference<>(fixture.store.findPoint(1L).orElseThrow());

        for (long tick = 3L; tick <= 9L; tick++) fixture.record(tick);

        assertTrue(collected(dropped), "the evicted point is still reachable from the store");
        // The one the test is holding survived eviction unchanged.
        assertEquals(2L, held.tickIndex());
        assertEquals(200.0, held.site().currentItPowerWatts());
        assertTrue(fixture.store.findPoint(2L).isEmpty());
        assertEquals(3, fixture.store.reducedSize());
    }

    @Test
    void forgetsEverythingWhenItIsCleared() {
        Fixture fixture = new Fixture(new SiteHistoryPolicy(3, 6));
        for (long tick = 1L; tick <= 5L; tick++) fixture.record(tick);
        fixture.store.prepare(fixture.snapshot(6L));

        fixture.store.clear();

        assertEquals(0, fixture.store.reducedSize());
        assertEquals(0, fixture.store.fullSize());
        assertEquals(0L, fixture.store.lastRecordedTickIndex());
        assertFalse(fixture.store.hasPrepared());
        // A cleared store accepts tick 1 again, which is what a restarted run produces.
        fixture.record(1L);
        assertEquals(1L, fixture.store.lastRecordedTickIndex());
    }

    // A real run

    @Test
    void recordsARealTwoRoomRunAndAnswersAtEveryLevel() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-real");
        SiteHistoryStore store = new SiteHistoryStore(identity, new SiteHistoryPolicy(2, 6));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, MINUTE, RoomSeedPolicy.of(20_261_222L));
        RoomCode room = new RoomCode("ROOM-01");
        for (int tick = 0; tick < 5; tick++) {
            coordinator.step();
            store.prepare(coordinator.lastSnapshot().orElseThrow());
            store.commit();
        }

        assertEquals(5L, store.lastRecordedTickIndex());
        assertEquals(5, store.reducedSize());
        assertEquals(2, store.fullSize());
        SiteHistoryPage<SiteOperationalRow> siteSeries =
                store.siteSeries(SiteHistoryQuery.between(1L, 5L));
        assertEquals(5, siteSeries.samples().size());
        assertEquals(3, store.aisleSeries(room, "HA03", SiteHistoryQuery.between(3L, 5L))
                .samples().size());
        SiteHistoryPage<ServerDetailSample> server = store.serverSeries(room,
                new ServerLocation("C01", new RackCode("R01"), "S01"),
                SiteHistoryQuery.between(1L, 5L));
        assertTrue(server.subjectKnown());
        assertEquals(2, server.samples().size());
        assertEquals(List.of(4L, 5L),
                server.samples().stream().map(SiteHistorySample::tickIndex).toList());
        ServerDetailSample sample = server.samples().get(1).value();
        assertEquals("C01", sample.location().column());
        assertEquals(sample.energy().currentPowerWatts(), sample.temperature().currentPowerWatts());
        assertEquals(sample.temperature().temperatureCelsius(), sample.health().temperatureCelsius());
        assertTrue(server.outOfRetention());
    }

    // Helpers

    private static boolean collected(WeakReference<?> reference) throws InterruptedException {
        for (int attempt = 0; attempt < 40 && reference.get() != null; attempt++) {
            System.gc();
            Thread.sleep(10L);
        }
        return reference.get() == null;
    }

    /** One room, one aisle, one rack; tick {@code t} draws {@code 100 x t} watts. */
    private static final class Fixture {

        private final DatacenterSiteDefinition site = SiteAggregateFixtures.siteDefinition(ROOM_01);
        private final SiteSeriesIdentity identity;
        private final SiteHistoryStore store;

        private Fixture(SiteHistoryPolicy policy) {
            this.identity = SiteSeriesIdentity.of(site, MINUTE, "run-fixture");
            this.store = new SiteHistoryStore(identity, policy);
        }

        private DatacenterSimulationStepSnapshot capture(long tick) {
            double power = 100.0 * tick;
            return SiteAggregateFixtures.room()
                    .tick(tick, 60.0 * tick)
                    .itPower(50.0, 10_000.0, power)
                    .itEnergy(power / 60.0)
                    .coolingPower(100.0)
                    .coolingEnergy(1.0, 0.0)
                    .roomCoolingCapacity(100.0, 30_000.0, 40_000.0, 50_000.0)
                    .servers(10, 8, 30.0, 0.5)
                    .alsoAsColumnAndGroup()
                    .build();
        }

        private DatacenterSiteSnapshot snapshot(long tick) {
            return DatacenterSiteSnapshot.of(site, SiteAggregateFixtures.minuteTick(tick),
                    SiteAggregateFixtures.site(ROOM_01, capture(tick)));
        }

        private void record(long tick) {
            store.prepare(snapshot(tick));
            store.commit();
        }
    }
}

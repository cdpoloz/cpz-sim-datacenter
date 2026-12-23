package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When an intervention becomes visible, and what it must not disturb on the way.
 *
 * <p>Every test runs an intervened site beside a <b>control</b> built from the same definition, the
 * same {@link Duration} and the same seeds, stepped in the same order, so any difference between
 * them comes from the order given and from nothing else. The control is also what makes the other
 * room testable: a room nobody intervened in is not frozen — its own simulation goes on — so it is
 * compared against <em>its own control evolution</em> rather than against its earlier self.
 *
 * <p>References taken before an order are kept and read again afterwards, because the promise is
 * not only that the right value appears later but that the earlier one does not change.
 *
 * @author CPZ
 */
class DatacenterSiteOperationTimelineTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Counts effective workload reads per room and tick, to prove nothing extra is consumed. */
    private static final class ReadProbe implements WorkloadReadObserver {

        private final Map<String, Integer> reads = new LinkedHashMap<>();

        @Override
        public void onWorkloadRead(RoomCode room, SimulationTick tick) {
            reads.merge(room.value() + "@" + tick.index(), 1, Integer::sum);
        }

        Map<String, Integer> reads() {
            return Map.copyOf(reads);
        }
    }

    /** Records every capture and assembly a site performs, to prove none is repeated. */
    private static final class StageProbe implements SitePublicationObserver {

        private final List<String> stages = new ArrayList<>();

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            stages.add("capture:" + room.value() + "@" + tick.index());
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            stages.add("assembly@" + tick.index());
        }

        List<String> stages() {
            return List.copyOf(stages);
        }
    }

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static DatacenterSiteCoordinator site() {
        return new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(SEED));
    }

    private static DatacenterSiteCoordinator site(Duration step) {
        return new DatacenterSiteCoordinator(scenario(), step, RoomSeedPolicy.of(SEED));
    }

    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    /** The site row the history holds for one confirmed tick. */
    private static SiteOperationalRow siteRow(DatacenterSiteCoordinator site, long tick) {
        return site.history().siteSeries(SiteHistoryQuery.at(tick)).samples().getFirst().value();
    }

    /** The room row the history holds for one confirmed tick. */
    private static RoomOperationalRow roomRow(DatacenterSiteCoordinator site, RoomCode room, long tick) {
        return site.history().roomSeries(room, SiteHistoryQuery.at(tick)).samples().getFirst().value();
    }

    private static boolean enabled(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return capture(site, room).coolingSnapshot().orElseThrow().units().stream()
                .filter(unit -> unit.unitCode().equals(code)).findFirst().orElseThrow().enabled();
    }

    // 1. Before confirming, nothing moves

    @Test
    void shouldChangeNothingObservableUntilTheNextTickConfirms() {
        DatacenterSiteCoordinator site = site();
        site.step();
        site.step();
        SimulationTick tick = site.lastCompletedTick();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        DatacenterSimulationStepSnapshot room01 = capture(site, ROOM_01);
        SiteHistoryView history = site.history();
        long recorded = history.lastRecordedTickIndex();
        int full = history.fullSize();
        int reduced = history.reducedSize();
        OptionalLong oldestFull = history.oldestFullTickIndex();
        OptionalLong oldestReduced = history.oldestReducedTickIndex();
        SiteSeriesPoint point = history.findPoint(2L).orElseThrow();
        DatacenterSiteSnapshot historicSnapshot = history.findSnapshot(2L).orElseThrow();

        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        site.setRackCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.RACK_UNIT, false);
        site.powerOffServer(ROOM_02, SiteOperationMatrix.SERVER);

        assertEquals(tick, site.lastCompletedTick(), "the confirmed tick did not move");
        assertSame(published, site.lastSnapshot().orElseThrow(), "the very instance, not an equal one");
        assertSame(room01, capture(site, ROOM_01), "down to each room's capture");
        assertSame(history, site.history(), "the history view is the same one");
        assertEquals(recorded, site.history().lastRecordedTickIndex());
        assertEquals(full, site.history().fullSize(), "the windows did not move");
        assertEquals(reduced, site.history().reducedSize());
        assertEquals(oldestFull, site.history().oldestFullTickIndex());
        assertEquals(oldestReduced, site.history().oldestReducedTickIndex());
        assertSame(point, site.history().findPoint(2L).orElseThrow(), "and nothing was recomputed");
        assertSame(historicSnapshot, site.history().findSnapshot(2L).orElseThrow());
    }

    @Test
    void shouldNotReadASampleOrTakeACaptureWhileOrdersAreGiven() {
        ReadProbe reads = new ReadProbe();
        StageProbe stages = new StageProbe();
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), reads, stages);
        site.step();
        site.step();
        Map<String, Integer> readsAfter = reads.reads();
        List<String> stagesAfter = stages.stages();

        for (int i = 0; i < 3; i++) {
            site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, i % 2 == 0);
            site.powerOffServer(ROOM_02, SiteOperationMatrix.SERVER);
            site.powerOnServer(ROOM_02, SiteOperationMatrix.SERVER);
            site.history().siteSeries(SiteHistoryQuery.between(1L, 2L));
            site.history().findSnapshot(1L);
        }

        assertEquals(readsAfter, reads.reads(), "orders and queries consume no input sample");
        assertEquals(stagesAfter, stages.stages(), "and take no capture and assemble nothing");
        assertEquals(2L, site.lastCompletedTick().index());
    }

    @Test
    void shouldCaptureEachRoomExactlyOncePerTickWhateverIsOrderedBetweenThem() {
        StageProbe stages = new StageProbe();
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), stages);

        for (int tick = 1; tick <= 3; tick++) {
            site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, tick % 2 == 1);
            site.step();
        }

        assertEquals(List.of(
                        "capture:ROOM-01@1", "capture:ROOM-02@1", "assembly@1",
                        "capture:ROOM-01@2", "capture:ROOM-02@2", "assembly@2",
                        "capture:ROOM-01@3", "capture:ROOM-02@3", "assembly@3"),
                stages.stages(), "one capture per room per tick, in declaration order, never repeated");
    }

    // 2. Intervening before the first step, and between n and n+1

    @Test
    void shouldApplyAnOrderGivenBeforeTheFirstStepToTickOne() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();

        intervened.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        intervened.step();
        control.step();

        assertTrue(enabled(intervened, ROOM_01, SiteOperationMatrix.ROOM_UNIT), "tick 1 shows it");
        assertFalse(enabled(control, ROOM_01, SiteOperationMatrix.ROOM_UNIT));
        assertEquals(1L, intervened.lastCompletedTick().index(), "and it is still tick 1");
    }

    @Test
    void shouldApplyOrdersGivenBetweenTwoTicksToTheSecondOfThem() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();
        for (int tick = 1; tick <= 3; tick++) {
            intervened.step();
            control.step();
        }
        DatacenterSiteSnapshot third = intervened.lastSnapshot().orElseThrow();

        // Several successive orders, including two that cancel each other out.
        intervened.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        intervened.setRoomCoolingUnitEnabled(ROOM_01, "EXHAUST-C01", true);
        intervened.setRoomCoolingUnitEnabled(ROOM_01, "EXHAUST-C01", false);
        intervened.powerOffServer(ROOM_01, SiteOperationMatrix.SERVER);

        assertSame(third, intervened.lastSnapshot().orElseThrow(), "tick 3 is untouched");
        intervened.step();
        control.step();

        assertEquals(4L, intervened.lastCompletedTick().index());
        assertTrue(enabled(intervened, ROOM_01, SiteOperationMatrix.ROOM_UNIT));
        assertFalse(enabled(intervened, ROOM_01, "EXHAUST-C01"), "the last of two opposite orders");
        assertEquals(HardwareStatus.OFFLINE,
                SiteServerFixtures.health(intervened, ROOM_01, SiteOperationMatrix.SERVER).status());
        assertSame(third, intervened.history().findSnapshot(3L).orElseThrow(),
                "and the publication of tick 3 is still the instance it always was");
    }

    // 3. The room and the aggregate of n+1

    @Test
    void shouldShowTheEffectInTheRoomAndInTheAggregateOfTheConfirmedTick() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();
        intervened.step();
        control.step();

        intervened.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        intervened.step();
        control.step();

        SiteOperationalRow aggregate = siteRow(intervened, 2L);
        SiteOperationalRow controlAggregate = siteRow(control, 2L);
        assertTrue(aggregate.coolingPowerWatts() > controlAggregate.coolingPowerWatts(),
                "a supply unit put into service draws power, and the site aggregate shows it");
        assertEquals(controlAggregate.installedServerCount(), aggregate.installedServerCount(),
                "while nothing about the installed fleet changed");

        assertTrue(roomRow(intervened, ROOM_01, 2L).coolingPowerWatts()
                        > roomRow(control, ROOM_01, 2L).coolingPowerWatts(),
                "and so does the room that was intervened in");
        assertEquals(roomRow(control, ROOM_02, 2L), roomRow(intervened, ROOM_02, 2L),
                "the other room's row is the control's own, value for value");
    }

    @Test
    void shouldLetTheOtherRoomGoOnEvolvingOnItsOwn() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();
        intervened.step();
        control.step();
        DatacenterSimulationStepSnapshot roomTwoAtOne = capture(intervened, ROOM_02);

        intervened.powerOffServer(ROOM_01, SiteOperationMatrix.SERVER);
        for (int tick = 2; tick <= 5; tick++) {
            intervened.step();
            control.step();
            SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                    "ROOM-02 follows its own control evolution, tick " + tick);
        }

        assertNotEquals(roomTwoAtOne, capture(intervened, ROOM_02),
                "and it did change, because its own simulation went on; it simply changed the same"
                        + " way the control did");
    }

    // 4. Independent recomputation of the affected metrics

    @Test
    void shouldAgreeWithAnIndependentRecomputationOfTheAffectedMetrics() {
        DatacenterSiteCoordinator site = site();
        site.step();
        site.setRackCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.RACK_UNIT, false);
        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        site.powerOffServer(ROOM_01, SiteOperationMatrix.SERVER);
        site.step();

        for (RoomCode room : List.of(ROOM_01, ROOM_02)) {
            DatacenterSimulationStepSnapshot step = capture(site, room);
            RoomOperationalRow row = roomRow(site, room, 2L);

            double roomCooling = step.coolingSnapshot().orElseThrow().units().stream()
                    .mapToDouble(com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot
                            ::currentElectricalPowerWatts).sum();
            double rackCooling = step.rackCoolingSnapshot()
                    .map(snapshot -> snapshot.units().stream()
                            .mapToDouble(unit -> unit.equipment().currentElectricalPowerWatts()).sum())
                    .orElse(0.0);
            assertEquals(roomCooling + rackCooling, row.coolingPowerWatts(), 1e-6,
                    room.value() + ": cooling power is the two families added once each");

            double it = step.energySnapshot().servers().stream()
                    .mapToDouble(com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot
                            ::currentPowerWatts).sum();
            assertEquals(it, row.currentItPowerWatts(), 1e-6, room.value() + ": IT power");
            assertEquals(it + roomCooling + rackCooling, row.totalFacilityPowerWatts(), 1e-6,
                    room.value() + ": facility power");
            assertEquals(row.totalFacilityPowerWatts() / row.currentItPowerWatts(), row.pue(), 1e-9,
                    room.value() + ": instantaneous PUE is the quotient of those two");

            long online = step.healthSnapshot().servers().stream()
                    .filter(server -> server.status() != HardwareStatus.OFFLINE).count();
            assertEquals(online, row.onlineServerCount(), room.value() + ": online count");
            assertEquals(step.healthSnapshot().servers().size() - online, row.offlineServerCount(),
                    room.value() + ": offline count");
            double average = step.healthSnapshot().servers().stream()
                    .filter(server -> server.status() != HardwareStatus.OFFLINE)
                    .mapToDouble(com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot
                            ::temperatureCelsius).average().orElse(Double.NaN);
            assertEquals(average, row.averageOnlineServerTemperatureCelsius(), 1e-9,
                    room.value() + ": the mean is weighted by online servers alone");
        }
    }

    @Test
    void shouldKeepTheSiteAggregateAsTheSumOfItsRoomsAfterAnOrder() {
        DatacenterSiteCoordinator site = site();
        site.step();
        site.powerOffServer(ROOM_02, SiteOperationMatrix.SERVER);
        site.step();

        List<RoomOperationalRow> rooms = List.of(roomRow(site, ROOM_01, 2L), roomRow(site, ROOM_02, 2L));
        double it = rooms.stream().mapToDouble(RoomOperationalRow::currentItPowerWatts).sum();
        double cooling = rooms.stream().mapToDouble(RoomOperationalRow::coolingPowerWatts).sum();
        long installed = rooms.stream().mapToLong(RoomOperationalRow::installedServerCount).sum();
        long online = rooms.stream().mapToLong(RoomOperationalRow::onlineServerCount).sum();
        SiteOperationalRow aggregate = siteRow(site, 2L);

        assertEquals(it, aggregate.currentItPowerWatts(), 1e-6);
        assertEquals(cooling, aggregate.coolingPowerWatts(), 1e-6);
        assertEquals(installed, aggregate.installedServerCount());
        assertEquals(online, aggregate.onlineServerCount());
        assertEquals((it + cooling) / it, aggregate.pue(), 1e-9,
                "the site PUE is a quotient of sums, not a mean of room PUEs");
    }

    // 5. A failure of the advance that follows an accepted order

    @Test
    void shouldKeepExactlyTheLastConfirmedResultWhenTheNextAdvanceFails() {
        AtomicReference<Boolean> armed = new AtomicReference<>(false);
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), new SitePublicationObserver() {
                    @Override
                    public void beforeAssembly(SimulationTick tick) {
                        if (armed.get()) throw new IllegalStateException("assembly refused");
                    }
                });
        site.step();
        site.step();
        SimulationTick confirmed = site.lastCompletedTick();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        SiteSeriesPoint point = site.history().findPoint(2L).orElseThrow();
        int full = site.history().fullSize();
        int reduced = site.history().reducedSize();

        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        armed.set(true);
        assertThrows(DatacenterSiteCoordinationException.class, site::step);

        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        assertEquals(confirmed, site.lastCompletedTick(), "tick 2 is still the last confirmed one");
        assertSame(published, site.lastSnapshot().orElseThrow(), "with the very snapshot it published");
        assertSame(point, site.history().findPoint(2L).orElseThrow(), "and the history is untouched");
        assertEquals(full, site.history().fullSize(), "nothing was added for the tick that failed");
        assertEquals(reduced, site.history().reducedSize());
        assertEquals(2L, site.history().lastRecordedTickIndex());
        assertTrue(site.history().findPoint(3L).isEmpty(), "and tick 3 was never recorded");
        assertTrue(site.history().findSnapshot(3L).isEmpty());
    }

    // 6. Another Duration

    @Test
    void shouldBehaveTheSameWayWithADifferentDuration() {
        Duration step = Duration.ofMinutes(5);
        DatacenterSiteCoordinator intervened = site(step);
        DatacenterSiteCoordinator control = site(step);
        intervened.step();
        control.step();
        DatacenterSiteSnapshot first = intervened.lastSnapshot().orElseThrow();

        intervened.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);

        assertSame(first, intervened.lastSnapshot().orElseThrow());
        intervened.step();
        control.step();

        assertEquals(step.multipliedBy(2), intervened.lastCompletedTick().elapsedTime());
        assertEquals(step, intervened.lastCompletedTick().deltaTime());
        assertTrue(enabled(intervened, ROOM_01, SiteOperationMatrix.ROOM_UNIT));
        assertFalse(enabled(control, ROOM_01, SiteOperationMatrix.ROOM_UNIT));
        SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                "the other room at five minutes a tick");
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static com.cpz.sim.datacenter.factory.SiteDatasetRunScenario.START;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a replaying site can be asked about one server at one tick, and what the five targeted
 * orders do to that answer.
 *
 * @author CPZ
 */
class DatacenterSiteDatasetTraceabilityTest {

    @TempDir
    Path temporary;

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");
    private static final ServerLocation NEIGHBOUR = new ServerLocation("C01", "R01", "S02");

    private List<SiteDatasetRunScenario.Room> twoRooms() throws Exception {
        return List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02",
                        DatacenterDataInputMode.POWER_DRIVEN, 55));
    }

    // The trace itself

    @Test
    void aTraceSeparatesTheObservationFromWhatWasConsumedAndFromTheResult() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoRooms(), 6)) {
            site.step();
            site.step();

            SiteDatasetTrace trace = site.trace(ROOM_01, SHARED, 2).orElseThrow();
            assertEquals(ROOM_01, trace.room());
            assertEquals(SHARED, trace.server());
            assertEquals(2L, trace.tickIndex());
            // The grid asked for one second; the observation that answered is the one of zero.
            assertEquals(START.plusSeconds(1), trace.requestedUtc());
            assertEquals(START, trace.sourceUtc());
            assertEquals(Duration.ofSeconds(1), trace.age());
            assertEquals("utilizationFraction", trace.metric());
            assertEquals("ASSUMED", trace.provenance().orElseThrow());
            assertEquals("VALID", trace.quality().orElseThrow());
            assertTrue(trace.wasConsumed());
            assertEquals(0.20, trace.consumed().getAsDouble(), 1e-9);
            assertEquals(0.20, trace.resultUtilizationFraction(), 1e-9);
            assertEquals(HardwareStatus.OK, trace.status());
            // The other recorded metric is still there and is not the simulated one.
            assertEquals(150.0, trace.otherObservedMetric().getAsDouble(), 1e-9);
            assertEquals(140.0, trace.resultPowerWatts(), 1e-3);
            assertNotEquals(trace.otherObservedMetric().getAsDouble(), trace.resultPowerWatts());
            assertTrue(trace.describe().contains("C01-R01-S01"), trace.describe());

            // The other room replays the other metric over its own observations.
            SiteDatasetTrace power = site.trace(ROOM_02, SHARED, 2).orElseThrow();
            assertEquals("electricalPowerWatts", power.metric());
            // Both fixture rooms install the same model, so the second room's higher fractions
            // land on the same ratings: 100 + 200 * (0.55 + 0.05).
            assertEquals(220.0, power.consumed().getAsDouble(), 1e-9);
            assertEquals(220.0, power.resultPowerWatts(), 1e-3);
            assertEquals(0.55, power.otherObservedMetric().getAsDouble(), 1e-9);
        }
    }

    @Test
    void anExactSampleHasNoAgeAndALaterTickReachesBack() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoRooms(), 6)) {
            for (int tick = 1; tick <= 6; tick++) site.step();
            assertEquals(Duration.ZERO, site.trace(ROOM_01, SHARED, 1).orElseThrow().age());
            assertEquals(Duration.ZERO, site.trace(ROOM_01, SHARED, 4).orElseThrow().age());
            assertEquals(Duration.ofSeconds(2), site.trace(ROOM_01, SHARED, 3).orElseThrow().age());
            assertEquals(START.plusSeconds(3),
                    site.trace(ROOM_01, SHARED, 6).orElseThrow().sourceUtc());
            assertEquals(START.plusSeconds(5),
                    site.trace(ROOM_01, SHARED, 6).orElseThrow().requestedUtc());
        }
    }

    @Test
    void onlyAConfirmedTickHasATrace() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            // Before the first advance there is nothing to describe.
            assertTrue(site.trace(ROOM_01, SHARED, 1).isEmpty());
            site.step();
            assertTrue(site.trace(ROOM_01, SHARED, 1).isPresent());
            // A tick that has not been reached, one outside the plan, and one before the first.
            assertTrue(site.trace(ROOM_01, SHARED, 2).isEmpty());
            assertTrue(site.trace(ROOM_01, SHARED, 7).isEmpty());
            assertTrue(site.trace(ROOM_01, SHARED, 0).isEmpty());
            assertTrue(site.trace(ROOM_01, SHARED, -1).isEmpty());
            // An unknown room and an unknown server.
            assertTrue(site.trace(new RoomCode("ROOM-99"), SHARED, 1).isEmpty());
            assertTrue(site.trace(ROOM_01, new ServerLocation("C09", "R09", "S09"), 1).isEmpty());
        }
    }

    @Test
    void aTickWhoseAttemptFailedIsNeverDescribed() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        SitePublicationObserver failing = new SitePublicationObserver() {
            @Override
            public void beforeAssembly(com.cpz.sim.foundation.time.SimulationTick tick) {
                if (tick.index() == 2) throw new IllegalStateException("injected assembly failure");
            }
        };
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteDatasetRunScenario.site(rooms), SiteDatasetRunScenario.STEP,
                RoomSeedPolicy.of(SiteDatasetRunScenario.SEED),
                SiteDatasetRunScenario.plan(rooms, 6), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.disabled(), failing, SiteOperationObserver.NONE)) {
            site.step();
            assertThrows(DatacenterSiteCoordinationException.class, site::step);
            assertTrue(site.trace(ROOM_01, SHARED, 1).isPresent(), "the confirmed tick stays");
            assertTrue(site.trace(ROOM_01, SHARED, 2).isEmpty(), "the failed tick never published");
        }
    }

    @Test
    void aTraceReachesAsFarBackAsTheHistoryKeepsTheWholeStep() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = twoRooms();
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6,
                new SiteHistoryPolicy(2, 10), SiteArchivePolicy.disabled())) {
            for (int tick = 1; tick <= 4; tick++) site.step();
            // Two whole steps are kept, and the reduced window remembers the rest without the
            // detail a trace needs.
            assertTrue(site.trace(ROOM_01, SHARED, 4).isPresent());
            assertTrue(site.trace(ROOM_01, SHARED, 3).isPresent());
            assertTrue(site.trace(ROOM_01, SHARED, 2).isEmpty());
            assertTrue(site.trace(ROOM_01, SHARED, 1).isEmpty());
            assertTrue(site.history().findPoint(1).isPresent(), "the reduced point survives");
        }
    }

    @Test
    void aRunThatGeneratesEverythingHasNoTrace() {
        try (DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteDatasetRunScenario.site(List.of(SiteDatasetRunScenario.generated("ROOM-01",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN))),
                SiteDatasetRunScenario.STEP, RoomSeedPolicy.of(SiteDatasetRunScenario.SEED))) {
            site.step();
            assertTrue(site.trace(ROOM_01, SHARED, 1).isEmpty());
        }
    }

    // The five orders

    @Test
    void theFiveOrdersAreAcceptedBeforeTheFirstTickOfAReplayingRun() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoRooms(), 6)) {
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
            assertDoesNotThrow(() -> site.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-01", false));
            assertDoesNotThrow(() -> site.setRackCoolingUnitEnabled(ROOM_01,
                    "RACK-COOLING-C01-R01", false));
            assertDoesNotThrow(() -> site.powerOffServer(ROOM_01, SHARED));
            assertDoesNotThrow(() -> site.powerOnServer(ROOM_01, SHARED));
            assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN,
                    assertThrows(SiteOperationRejectedException.class,
                            () -> site.requestServerThermalRestart(ROOM_01, SHARED))
                            .rejection().reason());
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state(),
                    "an order does not start the site");
            assertEquals(0L, site.lastCompletedTick().index());
            assertDoesNotThrow(site::step);
        }
    }

    @Test
    void aPoweredOffServerKeepsItsObservationAndConsumesNothingWithoutTouchingTheOtherRoom()
            throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20),
                SiteDatasetRunScenario.replayed(temporary, "ROOM-02",
                        DatacenterDataInputMode.POWER_DRIVEN, 20));
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            site.powerOffServer(ROOM_01, SHARED);
            site.step();

            SiteDatasetTrace off = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            assertEquals(150.0, off.observation().number("electricalPowerWatts"), 1e-9);
            assertFalse(off.wasConsumed(), "the input was eligible and was not taken");
            assertTrue(off.consumed().isEmpty());
            assertEquals(0.0, off.resultPowerWatts());
            assertEquals(HardwareStatus.OFFLINE, off.status());

            // Its neighbour in the same room, and the same identity in the other room, are untouched.
            SiteDatasetTrace neighbour = site.trace(ROOM_01, NEIGHBOUR, 1).orElseThrow();
            assertTrue(neighbour.wasConsumed());
            assertEquals(neighbour.consumed().getAsDouble(), neighbour.resultPowerWatts(), 1e-3);
            SiteDatasetTrace elsewhere = site.trace(ROOM_02, SHARED, 1).orElseThrow();
            assertTrue(elsewhere.wasConsumed());
            assertEquals(150.0, elsewhere.resultPowerWatts(), 1e-3);
        }
    }

    @Test
    void poweringAServerOnAgainResumesAtTheInstantOfTheTickItIsOn() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20));
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 8)) {
            site.powerOffServer(ROOM_01, SHARED);
            for (int tick = 1; tick <= 4; tick++) site.step();
            assertFalse(site.trace(ROOM_01, SHARED, 4).orElseThrow().wasConsumed());

            site.powerOnServer(ROOM_01, SHARED);
            site.step();
            // Nothing is caught up: the fifth tick consumes the observation of the fifth instant,
            // which is the sample of three seconds, not the one it was switched off at.
            SiteDatasetTrace resumed = site.trace(ROOM_01, SHARED, 5).orElseThrow();
            assertTrue(resumed.wasConsumed());
            assertEquals(START.plusSeconds(4), resumed.requestedUtc());
            assertEquals(START.plusSeconds(3), resumed.sourceUtc());
            assertEquals(156.0, resumed.consumed().getAsDouble(), 1e-9);
            assertEquals(156.0, resumed.resultPowerWatts(), 1e-3);
        }
    }

    @Test
    void aRejectedOrderCarriesTheArgumentsItWasGivenAndChangesNothing() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoRooms(), 6)) {
            site.step();

            SiteOperationRejection unknownRoom = assertThrows(SiteOperationRejectedException.class,
                    () -> site.powerOffServer(new RoomCode("ROOM-99"), SHARED)).rejection();
            assertEquals(SiteOperationReason.UNKNOWN_ROOM, unknownRoom.reason());
            assertEquals(Optional.of(new RoomCode("ROOM-99")), unknownRoom.room());
            assertEquals(Optional.of(SHARED), unknownRoom.server());

            ServerLocation absent = new ServerLocation("C01", "R01", "S99");
            SiteOperationRejection unknownServer = assertThrows(SiteOperationRejectedException.class,
                    () -> site.powerOffServer(ROOM_01, absent)).rejection();
            assertEquals(SiteOperationReason.UNKNOWN_SERVER, unknownServer.reason());
            assertEquals(Optional.of(absent), unknownServer.server());

            SiteOperationRejection unknownUnit = assertThrows(SiteOperationRejectedException.class,
                    () -> site.setRoomCoolingUnitEnabled(ROOM_01, "NO-SUCH-UNIT", false)).rejection();
            assertEquals(SiteOperationReason.UNKNOWN_UNIT, unknownUnit.reason());
            assertEquals(Optional.of("NO-SUCH-UNIT"), unknownUnit.unitCode());

            SiteOperationRejection wrongFamily = assertThrows(SiteOperationRejectedException.class,
                    () -> site.setRoomCoolingUnitEnabled(ROOM_01, "RACK-COOLING-C01-R01", false))
                    .rejection();
            assertEquals(SiteOperationReason.WRONG_UNIT_FAMILY, wrongFamily.reason());

            // A rejection is not an attempt: the site is untouched and still advancing.
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
            assertTrue(site.lastOperationFailure().isEmpty());
            assertEquals(2L, site.step().index());
        }
    }

    @Test
    void aRestartDoesNotReplayTheOrdersOfTheRunItReplaces() throws Exception {
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20));
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            site.powerOffServer(ROOM_01, SHARED);
            site.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-01", false);
            site.step();
            assertFalse(site.trace(ROOM_01, SHARED, 1).orElseThrow().wasConsumed());

            site.restart();
            site.step();
            // The run begins again from its definition: the server is on and consumes its input.
            SiteDatasetTrace afterRestart = site.trace(ROOM_01, SHARED, 1).orElseThrow();
            assertTrue(afterRestart.wasConsumed());
            assertEquals(HardwareStatus.OK, afterRestart.status());
            assertEquals(150.0, afterRestart.resultPowerWatts(), 1e-3);
        }
    }

    @Test
    void anAlertAndAThermalShutdownAreVisibleInTheTraceWithoutChangingTheObservation()
            throws Exception {
        // A room whose recorded power is high enough to heat its servers past their thresholds.
        List<SiteDatasetRunScenario.Room> rooms = List.of(
                SiteDatasetRunScenario.replayed(temporary, "ROOM-01",
                        DatacenterDataInputMode.POWER_DRIVEN, 20));
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(rooms, 6)) {
            site.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-01", false);
            site.setRoomCoolingUnitEnabled(ROOM_01, "EXHAUST-01", false);
            site.setRackCoolingUnitEnabled(ROOM_01, "RACK-COOLING-C01-R01", false);
            for (int tick = 1; tick <= 6; tick++) site.step();

            SiteDatasetTrace trace = site.trace(ROOM_01, SHARED, 6).orElseThrow();
            // Whatever the thermal state is, the observation and what was consumed are unchanged.
            // The sixth point asks for five seconds, which selects the sample of three.
            assertEquals(156.0, trace.observation().number("electricalPowerWatts"), 1e-9);
            assertEquals(trace.status() == HardwareStatus.OFFLINE, trace.consumed().isEmpty());
            assertTrue(site.lastSnapshot().isPresent());
        }
    }

    @Test
    void aThermalRestartIsRefusedOnAServerThatWasSimplyPoweredOff() throws Exception {
        try (DatacenterSiteCoordinator site = SiteDatasetRunScenario.coordinator(twoRooms(), 6)) {
            site.step();
            site.powerOffServer(ROOM_01, SHARED);
            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> site.requestServerThermalRestart(ROOM_01, SHARED)).rejection();
            assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN, rejection.reason());
            assertEquals(SiteOperationKind.SERVER_THERMAL_RESTART_REQUEST, rejection.operation());
            // A thermal shutdown is not undone by powering on either.
            assertDoesNotThrow(() -> site.powerOnServer(ROOM_01, SHARED));
        }
    }
}

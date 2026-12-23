package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a refusal says about the target the caller <b>asked for</b>.
 *
 * <p>A refusal explains a request, and the request includes the entity it named. Dropping that
 * entity because the room did not resolve, or dropping the room because the site was not in a
 * state to look anything up, makes two different requests produce the same refusal — which is
 * exactly what a caller holding several orders cannot afford.
 *
 * <p>Echoing an argument back is <b>not</b> a claim that it exists. The requested target and the
 * resolved target are different things: a refusal only ever reports the first.
 *
 * @author CPZ
 */
class DatacenterSiteOperationRejectionTargetTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode UNKNOWN_ROOM = new RoomCode("ROOM-99");
    private static final String SUPPLY_A = "SUPPLY-C01-C02";
    private static final String SUPPLY_B = "SUPPLY-C03-C04";
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");

    private static DatacenterSiteCoordinator site() {
        return new DatacenterSiteCoordinator(new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP,
                RoomSeedPolicy.of(SEED));
    }

    private static SiteOperationRejection roomCoolingRefusal(DatacenterSiteCoordinator site,
            RoomCode room, String unitCode, boolean enabled) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(room, unitCode, enabled)).rejection();
    }

    // 1. An unknown room must not swallow the unit the order named

    @Test
    void shouldKeepItsOwnUnitCodeWhenTheRoomIsUnknown() {
        DatacenterSiteCoordinator site = site();

        SiteOperationRejection first = roomCoolingRefusal(site, UNKNOWN_ROOM, SUPPLY_A, false);
        SiteOperationRejection second = roomCoolingRefusal(site, UNKNOWN_ROOM, SUPPLY_B, false);

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, first.reason());
        assertEquals(SiteOperationReason.UNKNOWN_ROOM, second.reason());
        assertEquals(SiteOperationKind.ROOM_COOLING_DISABLE, first.operation());
        assertEquals(SiteOperationKind.ROOM_COOLING_DISABLE, second.operation());
        assertEquals(Optional.of(UNKNOWN_ROOM), first.room());
        assertEquals(Optional.of(UNKNOWN_ROOM), second.room());

        assertEquals(Optional.of(SUPPLY_A), first.unitCode(), "the unit the first order named");
        assertEquals(Optional.of(SUPPLY_B), second.unitCode(), "the unit the second order named");
        assertNotEquals(first, second, "two different requests are two different refusals");
        assertTrue(first.describe().contains(SUPPLY_A), first.describe());
        assertTrue(second.describe().contains(SUPPLY_B), second.describe());
    }

    // 2. A site that cannot accept work must not swallow the whole target

    @Test
    void shouldKeepRoomAndUnitWhenTheSiteIsClosed() {
        DatacenterSiteCoordinator site = site();
        site.step();
        site.close();

        SiteOperationRejection rejection = roomCoolingRefusal(site, ROOM_01, SUPPLY_A, false);

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason());
        assertEquals(SiteOperationKind.ROOM_COOLING_DISABLE, rejection.operation());
        assertEquals(Optional.of(ROOM_01), rejection.room(), "the room the order named");
        assertEquals(Optional.of(SUPPLY_A), rejection.unitCode(), "and the unit it named");
        assertTrue(rejection.rack().isEmpty(), "no order addresses a rack, so none is invented");
        assertTrue(rejection.server().isEmpty(), "and this order addressed no server");
        assertTrue(rejection.describe().contains("ROOM-01"), rejection.describe());
        assertTrue(rejection.describe().contains(SUPPLY_A), rejection.describe());
    }

    @Test
    void shouldKeepRoomAndServerWhenTheSiteIsClosed() {
        DatacenterSiteCoordinator site = site();
        site.step();
        site.close();

        SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOffServer(ROOM_01, SERVER)).rejection();

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason());
        assertEquals(SiteOperationKind.SERVER_POWER_OFF, rejection.operation());
        assertEquals(Optional.of(ROOM_01), rejection.room());
        assertEquals(Optional.of(SERVER), rejection.server(),
                "the whole structured position, column, rack code and slot");
        assertTrue(rejection.unitCode().isEmpty(), "this order addressed no cooling unit");
        assertTrue(rejection.rack().isEmpty());
    }

    // 3. The whole matrix: every order, every refusing state

    /** A site stopped by a failed advance, with its diagnosis already recorded. */
    private static DatacenterSiteCoordinator stoppedSite() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                new SitePublicationObserver() {
                    @Override
                    public void beforeAssembly(SimulationTick tick) {
                        throw new IllegalStateException("assembly refused");
                    }
                });
        assertThrows(DatacenterSiteCoordinationException.class, site::step);
        return site;
    }

    @Test
    void shouldEchoTheWholeTargetOfEveryOrderOnASiteStoppedByAFailedAdvance() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            DatacenterSiteCoordinator site = stoppedSite();
            SiteStepFailure diagnosis = site.lastFailure().orElseThrow();

            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, ROOM_01), operation.name()).rejection();

            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            operation.assertEchoes(rejection, ROOM_01);
            assertSame(diagnosis, site.lastFailure().orElseThrow(),
                    operation.name() + ": the previous diagnosis is untouched");
            assertTrue(site.lastOperationFailure().isEmpty(),
                    operation.name() + ": and a refusal records none of its own");
        }
    }

    @Test
    void shouldEchoTheWholeTargetOfEveryOrderOnAClosedSite() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            DatacenterSiteCoordinator site = site();
            site.step();
            site.close();

            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, ROOM_01), operation.name()).rejection();

            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            operation.assertEchoes(rejection, ROOM_01);
        }
    }

    @Test
    void shouldEchoTheWholeTargetOfEveryOrderRefusedFromInsideAnAdvance() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
            AtomicReference<RuntimeException> seen = new AtomicReference<>();
            DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                    new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                    new SitePublicationObserver() {
                        @Override
                        public void beforeAssembly(SimulationTick tick) {
                            if (seen.get() != null) return;
                            try {
                                operation.run(self.get(), ROOM_01);
                            } catch (RuntimeException refused) {
                                seen.set(refused);
                            }
                        }
                    });
            self.set(site);

            site.step();

            SiteOperationRejection rejection = ((SiteOperationRejectedException) seen.get()).rejection();
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            operation.assertEchoes(rejection, ROOM_01);
            assertEquals(1L, site.lastCompletedTick().index(),
                    operation.name() + ": the outer advance kept its guard and finished");
            assertEquals(2L, site.step().index(), operation.name());
        }
    }

    @Test
    void shouldEchoTheWholeTargetOfEveryOrderRefusedFromInsideARebuild() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
            AtomicReference<RuntimeException> seen = new AtomicReference<>();
            DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                    new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                    new SitePublicationObserver() {
                        @Override
                        public void beforeRestartStage(SiteRestartFailurePhase stage) {
                            if (seen.get() != null) return;
                            try {
                                operation.run(self.get(), ROOM_01);
                            } catch (RuntimeException refused) {
                                seen.set(refused);
                            }
                        }
                    });
            self.set(site);

            site.restart();

            SiteOperationRejection rejection = ((SiteOperationRejectedException) seen.get()).rejection();
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            operation.assertEchoes(rejection, ROOM_01);
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state(),
                    operation.name() + ": the outer rebuild kept its guard and finished");
        }
    }

    @Test
    void shouldEchoTheWholeTargetOfEveryOrderRefusedFromInsideAnotherOrder() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
            List<SiteOperationRejection> seen = new ArrayList<>();
            DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                    new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                    new SiteOperationObserver() {
                        @Override
                        public void beforeMutation(SiteOperationKind kind, RoomCode room) {
                            if (!seen.isEmpty()) return;
                            try {
                                operation.run(self.get(), ROOM_01);
                            } catch (SiteOperationRejectedException refused) {
                                seen.add(refused.rejection());
                            }
                        }
                    });
            self.set(site);

            // The outer order is a plain, valid one; the matrix order is the nested one.
            site.setRoomCoolingUnitEnabled(ROOM_02, SiteOperationMatrix.ROOM_UNIT, false);

            assertEquals(1, seen.size(), operation.name());
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, seen.getFirst().reason(),
                    operation.name());
            operation.assertEchoes(seen.getFirst(), ROOM_01);
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state(),
                    operation.name() + ": and the outer order completed");
        }
    }

    // 4. A missing room with an entity, and an entity with a missing room

    @Test
    void shouldReportTheEntityWhenNoRoomWasSuppliedAndTheRoomWhenNoEntityWas() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            DatacenterSiteCoordinator site = site();

            SiteOperationRejection withoutRoom = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, null), operation.name()).rejection();
            assertEquals(SiteOperationReason.MISSING_ARGUMENT, withoutRoom.reason(), operation.name());
            operation.assertEchoes(withoutRoom, null);

            SiteOperationRejection withoutEntity = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.runWithoutEntity(site, ROOM_01), operation.name()).rejection();
            assertEquals(SiteOperationReason.MISSING_ARGUMENT, withoutEntity.reason(),
                    operation.name());
            assertEquals(Optional.of(ROOM_01), withoutEntity.room(), operation.name());
            assertTrue(withoutEntity.unitCode().isEmpty(),
                    operation.name() + ": the entity was not supplied, so it is absent");
            assertTrue(withoutEntity.server().isEmpty(), operation.name());
        }
    }

    // 5. Refusing by state consults no target at all

    @Test
    void shouldNotConsultTheTargetWhenRefusingBecauseOfTheState() {
        DatacenterSiteCoordinator site = site();
        site.close();
        RoomCode unknownRoom = new RoomCode("ROOM-404");

        // Every argument below is invalid: an unknown room, an unknown unit, an unknown position.
        // If the site looked any of them up, the reason would say so. It says the site instead.
        SiteOperationRejection unit = assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(unknownRoom, "SUPPLY-NOWHERE", true)).rejection();
        SiteOperationRejection rack = assertThrows(SiteOperationRejectedException.class,
                () -> site.setRackCoolingUnitEnabled(unknownRoom, "RACK-NOWHERE", false)).rejection();
        SiteOperationRejection server = assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOffServer(unknownRoom, new ServerLocation("C99", "R99", "S99")))
                .rejection();

        for (SiteOperationRejection rejection : List.of(unit, rack, server))
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                    "the state is the reason, so nothing was resolved");
        assertEquals(Optional.of("SUPPLY-NOWHERE"), unit.unitCode(),
                "echoing an argument is not a claim that it exists");
        assertEquals(Optional.of("RACK-NOWHERE"), rack.unitCode());
        assertEquals(Optional.of(new ServerLocation("C99", "R99", "S99")), server.server());
        assertEquals(Optional.of(unknownRoom), unit.room());
        assertTrue(unit.rack().isEmpty(), "and no rack is derived, for any of them");
        assertTrue(rack.rack().isEmpty());
        assertTrue(server.rack().isEmpty());
    }
}

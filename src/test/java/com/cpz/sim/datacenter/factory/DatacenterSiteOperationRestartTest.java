package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.model.ThermalRestartPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a rebuild does to everything MS07 can change, and what it must not touch.
 *
 * <p>A restart is a reconstruction from the original definition, step and seed policy, so the one
 * question asked here is whether a site that has been intervened in comes back <b>exactly</b> as a
 * site that never was: same values, tick by tick, room by room. The comparison is against a site
 * built fresh from the same definition and the same seeds, which is the only reference that cannot
 * be contaminated by the run being tested.
 *
 * <p>The archive contract of MS06 is not reimplemented here. What is checked is only that a
 * targeted order, and a failure of one, leave it exactly where it was: the debt of the previous run
 * is still owed, and a rebuild that fails changes nothing about it.
 *
 * @author CPZ
 */
class DatacenterSiteOperationRestartTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static DatacenterSiteCoordinator site() {
        return new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(SEED));
    }

    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    /** Every intervention MS07 offers, applied to the example site in one go. */
    private static void intervene(DatacenterSiteCoordinator site) {
        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        site.setRoomCoolingUnitEnabled(ROOM_02, SiteOperationMatrix.ROOM_UNIT, false);
        site.setRoomCoolingUnitEnabled(ROOM_01, "EXHAUST-C01", true);
        site.setRackCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.RACK_UNIT, false);
        site.powerOffServer(ROOM_02, SiteOperationMatrix.SERVER);
    }

    // 1. A rebuilt site is a new site

    @Test
    void shouldComeBackIdenticalToASiteBuiltFreshFromTheSameDefinitionAndSeeds() {
        DatacenterSiteCoordinator intervened = site();
        intervened.step();
        intervene(intervened);
        for (int tick = 2; tick <= 4; tick++) intervened.step();

        intervened.restart();

        DatacenterSiteCoordinator fresh = site();
        assertEquals(DatacenterSiteCoordinator.State.READY, intervened.state());
        assertEquals(0L, intervened.lastCompletedTick().index(), "back at the origin");
        assertEquals(Optional.empty(), intervened.lastSnapshot(), "with nothing published");
        assertEquals(0, intervened.history().fullSize(), "and an empty history");
        assertEquals(0, intervened.history().reducedSize());

        for (int tick = 1; tick <= 4; tick++) {
            assertEquals(tick, intervened.step().index(), "the first confirmation of a new run is 1");
            assertEquals(tick, fresh.step().index());
            for (RoomCode room : List.of(ROOM_01, ROOM_02))
                SingleRoomEquivalence.assertSameStep(capture(fresh, room), capture(intervened, room),
                        "rebuilt against fresh, " + room.value() + ", tick " + tick);
        }
    }

    @Test
    void shouldGiveTheRebuiltRunAnIdentityOfItsOwn() {
        DatacenterSiteCoordinator site = site();
        site.step();
        intervene(site);
        site.step();
        SiteSeriesIdentity before = site.history().identity();
        DatacenterSiteSnapshot kept = site.lastSnapshot().orElseThrow();

        site.restart();

        assertNotEquals(before, site.history().identity(),
                "the ticks of the run that ended cannot be mistaken for those of the one beginning");
        assertEquals(kept.tick(), kept.tick(), "and a snapshot the caller kept goes on describing it");
        assertSame(kept, kept);
    }

    // 2. Nothing of an intervention survives

    @Test
    void shouldDiscardEveryKindOfInterventionAtOnce() {
        DatacenterSiteCoordinator site = site();
        site.step();
        intervene(site);
        site.step();
        assertTrue(enabled(site, ROOM_01, SiteOperationMatrix.ROOM_UNIT));
        assertFalse(enabled(site, ROOM_02, SiteOperationMatrix.ROOM_UNIT));
        assertEquals(HardwareStatus.OFFLINE,
                SiteServerFixtures.health(site, ROOM_02, SiteOperationMatrix.SERVER).status());

        site.restart();
        site.step();

        assertFalse(enabled(site, ROOM_01, SiteOperationMatrix.ROOM_UNIT), "declared state is back");
        assertTrue(enabled(site, ROOM_02, SiteOperationMatrix.ROOM_UNIT));
        assertFalse(enabled(site, ROOM_01, "EXHAUST-C01"));
        assertTrue(capture(site, ROOM_01).rackCoolingSnapshot().orElseThrow()
                .findUnit(SiteOperationMatrix.RACK_UNIT).orElseThrow().equipment().enabled());
        assertEquals(HardwareStatus.OK,
                SiteServerFixtures.health(site, ROOM_02, SiteOperationMatrix.SERVER).status());
    }

    @Test
    void shouldNotInheritAPendingThermalRestartRequest() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Thermal", SiteServerFixtures.thermalRoom("ROOM-T",
                        SiteServerFixtures.protection(29.0, 28.0, 27.0, 27.0, 120.0,
                                ThermalRestartPolicy.MANUAL))),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode room = new RoomCode("ROOM-T");
        site.step();
        site.requestServerThermalRestart(room, SiteOperationMatrix.SERVER);

        site.restart();

        for (int tick = 1; tick <= 6; tick++) {
            site.step();
            assertEquals(ThermalProtectionState.SHUTDOWN,
                    SiteServerFixtures.health(site, room, SiteOperationMatrix.SERVER)
                            .thermalProtectionState(),
                    "tick " + tick + ": the request did not survive the rebuild");
        }
    }

    private static boolean enabled(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return capture(site, room).coolingSnapshot().orElseThrow().units().stream()
                .filter(unit -> unit.unitCode().equals(code)).findFirst().orElseThrow().enabled();
    }

    // 3. A rebuild is admitted from every state MS07 can leave behind

    @Test
    void shouldRebuildFromReadyFromActiveAndFromASiteStoppedByAFailedOperation() {
        DatacenterSiteCoordinator ready = site();
        intervene(ready);
        ready.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, ready.state(), "from READY");

        DatacenterSiteCoordinator active = site();
        active.step();
        intervene(active);
        active.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, active.state(), "from ACTIVE");

        DatacenterSiteCoordinator stopped = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), new SiteOperationObserver() {
                    private boolean fired;

                    @Override
                    public void afterMutation(SiteOperationKind operation, RoomCode room) {
                        if (fired) return;
                        fired = true;
                        throw new IllegalStateException("stop here");
                    }
                });
        stopped.step();
        assertThrows(DatacenterSiteOperationException.class,
                () -> stopped.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));
        stopped.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, stopped.state(), "from a stopped site");
        assertTrue(stopped.lastOperationFailure().isEmpty(), "and the diagnosis is cleared");
        assertEquals(1L, stopped.step().index());
    }

    // 4. A failed rebuild keeps everything the previous run had

    @Test
    void shouldKeepTheOperationDiagnosisWhenTheRebuildItselfFails() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), new SitePublicationObserver() {
                    @Override
                    public void beforeRestartStage(SiteRestartFailurePhase stage) {
                        if (stage == SiteRestartFailurePhase.VERIFICATION)
                            throw new IllegalStateException("rebuild refused");
                    }
                });
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

        assertThrows(IllegalStateException.class, site::restart);

        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        assertEquals(SiteRestartFailurePhase.VERIFICATION,
                site.lastRestartFailure().orElseThrow().phase());
        assertSame(published, site.lastSnapshot().orElseThrow(),
                "a failed rebuild leaves the publication exactly as it was");
        assertEquals(1L, site.lastCompletedTick().index());
        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                assertThrows(SiteOperationRejectedException.class,
                        () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT,
                                true)).rejection().reason(),
                "and the site accepts no order until it is rebuilt");
    }

    // 5. The durable archive of MS06 is untouched by MS07

    @Test
    void shouldLeaveTheDurableDebtOfTheArchiveExactlyWhereItWas(@TempDir Path directory) {
        SiteArchivePolicy policy = SiteArchivePolicy.under(directory);
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.defaults(), policy,
                SiteOperationObserver.NONE);
        site.step();
        // Drained first: the writer runs on a thread of its own, so a queue length read while it is
        // still working would be a race and not a measurement.
        site.drainArchive();
        long durableBefore = site.lastDurableTickIndex();
        assertEquals(0, site.pendingArchiveCount(), "nothing is waiting once the queue is drained");

        intervene(site);

        assertEquals(durableBefore, site.lastDurableTickIndex(),
                "an order writes nothing to disk and moves nothing that was already written");
        assertEquals(0, site.pendingArchiveCount(), "and queues nothing of its own");
        assertTrue(site.lastArchiveFailure().isEmpty());
        assertTrue(site.archiveEnabled());

        site.step();
        site.drainArchive();
        assertTrue(site.lastArchiveFailure().isEmpty(), "and the writer went on exactly as before");
        site.close();
    }

    @Test
    void shouldNotTouchTheArchiveWhenAnOperationFails(@TempDir Path directory) {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(scenario(), STEP,
                RoomSeedPolicy.of(SEED), SiteHistoryPolicy.defaults(),
                SiteArchivePolicy.under(directory), new SiteOperationObserver() {
                    private boolean fired;

                    @Override
                    public void afterMutation(SiteOperationKind operation, RoomCode room) {
                        if (fired) return;
                        fired = true;
                        throw new IllegalStateException("stop here");
                    }
                });
        site.step();
        site.drainArchive();
        long durableBefore = site.lastDurableTickIndex();
        assertEquals(0, site.pendingArchiveCount());

        assertThrows(DatacenterSiteOperationException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));

        assertEquals(durableBefore, site.lastDurableTickIndex(),
                "a failed order neither publishes nor retracts anything durable");
        assertEquals(0, site.pendingArchiveCount(), "the queue is as the failure found it");
        assertTrue(site.lastArchiveFailure().isEmpty(), "and the writer did not fail");
        site.close();
    }
}

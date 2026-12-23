package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a targeted order does when it cannot be carried out, and what it must leave untouched.
 *
 * <p>Two outcomes are kept rigorously apart, and the whole class is about not letting them blur:
 * a request <b>refused</b> during validation, which changed nothing and leaves the site working,
 * and a change that <b>failed after it began</b>, which may be half-applied and stops the site. The
 * second is induced through {@link SiteOperationObserver}, the internal seam that brackets the
 * execution phase, so the failure happens exactly where a real one would and not by setting a field.
 *
 * <p>Nothing here classifies by exception type. The same exception instance is thrown from
 * validation and from execution in the pair of tests that matter, and the outcomes still differ,
 * because what decides them is where the attempt was.
 *
 * @author CPZ
 */
class DatacenterSiteOperationFailureTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Fails on one edge of the execution phase, once, and records what it saw. */
    private static final class MutationProbe implements SiteOperationObserver {

        private final List<String> edges = new ArrayList<>();
        private final boolean failAfter;
        private final RuntimeException failure;
        private boolean fired;

        MutationProbe() {
            this(false, null);
        }

        MutationProbe(boolean failAfter, RuntimeException failure) {
            this.failAfter = failAfter;
            this.failure = failure;
        }

        @Override
        public void beforeMutation(SiteOperationKind operation, RoomCode room) {
            edges.add("before:" + operation + "@" + room.value());
            if (failure != null && !failAfter && !fired) {
                fired = true;
                throw failure;
            }
        }

        @Override
        public void afterMutation(SiteOperationKind operation, RoomCode room) {
            edges.add("after:" + operation + "@" + room.value());
            if (failure != null && failAfter && !fired) {
                fired = true;
                throw failure;
            }
        }

        List<String> edges() {
            return List.copyOf(edges);
        }
    }

    // Fixtures

    private static DatacenterSiteCoordinator site(SiteOperationObserver observer) {
        return new DatacenterSiteCoordinator(new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP,
                RoomSeedPolicy.of(SEED), observer);
    }

    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    private static boolean unitEnabled(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return capture(site, room).coolingSnapshot().orElseThrow().units().stream()
                .filter(unit -> unit.unitCode().equals(code)).findFirst().orElseThrow().enabled();
    }

    // 1. The execution phase really is bracketed

    @Test
    void shouldAnnounceBothEdgesOfEveryChangeAndNoneOfARefusal() {
        MutationProbe probe = new MutationProbe();
        DatacenterSiteCoordinator site = site(probe);

        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
        assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-NOWHERE", true));
        assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(new RoomCode("ROOM-99"),
                        SiteOperationMatrix.ROOM_UNIT, true));

        assertEquals(List.of("before:ROOM_COOLING_ENABLE@ROOM-01", "after:ROOM_COOLING_ENABLE@ROOM-01"),
                probe.edges(), "a refused request never reaches the execution phase");
    }

    @Test
    void shouldNotEnterTheExecutionPhaseForAnOrderThatIsAlreadyInTheRequestedState() {
        MutationProbe probe = new MutationProbe();
        DatacenterSiteCoordinator site = site(probe);

        // The server is operating, so powering it on asks for the state it is in.
        site.powerOnServer(ROOM_01, SiteOperationMatrix.SERVER);

        assertEquals(List.of(), probe.edges(),
                "an order that must do nothing writes nothing, so there is nothing to fail");
    }

    // 2. A failure after the change began

    @Test
    void shouldStopTheSiteWhenAChangeFailsAfterItHasBeenMade() {
        RuntimeException cause = new IllegalStateException("the controller gave up");
        DatacenterSiteCoordinator site = site(new MutationProbe(true, cause));
        site.step();
        SimulationTick confirmed = site.lastCompletedTick();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        boolean before = unitEnabled(site, ROOM_01, SiteOperationMatrix.ROOM_UNIT);

        DatacenterSiteOperationException thrown = assertThrows(DatacenterSiteOperationException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, !before));

        assertSame(cause, thrown.getCause(), "the very exception that was thrown, wrapped once");
        SiteOperationFailure failure = thrown.failure();
        assertSame(failure, site.lastOperationFailure().orElseThrow(), "the same immutable diagnosis");
        assertEquals(before ? SiteOperationKind.ROOM_COOLING_DISABLE
                : SiteOperationKind.ROOM_COOLING_ENABLE, failure.operation(),
                "the diagnosis names the order that was actually given");
        assertEquals(ROOM_01, failure.room());
        assertEquals(Optional.of(SiteOperationMatrix.ROOM_UNIT), failure.unitCode());
        assertEquals(IllegalStateException.class, failure.causeType());
        assertEquals(Optional.of("the controller gave up"), failure.causeMessage());
        assertEquals(confirmed, failure.lastCompletedTick(), "the tick the site had confirmed");

        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        assertEquals(confirmed, site.lastCompletedTick(), "no advance was invented");
        assertSame(published, site.lastSnapshot().orElseThrow(), "and the publication is untouched");
        assertTrue(site.lastFailure().isEmpty(), "an operation is not an advance");
        assertTrue(site.lastRestartFailure().isEmpty(), "and not a rebuild either");
    }

    @Test
    void shouldNotPretendToUndoAChangeThatHadAlreadyBeenMade() {
        DatacenterSiteCoordinator site = site(
                new MutationProbe(true, new IllegalStateException("after the write")));
        site.step();
        boolean before = unitEnabled(site, ROOM_01, SiteOperationMatrix.ROOM_UNIT);

        assertThrows(DatacenterSiteOperationException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, !before));

        // The site is stopped, so the only way to see the controller again is to rebuild it; what
        // matters here is that nothing claimed to have put it back, and that the site will not
        // advance over a state nobody can describe.
        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        assertThrows(IllegalStateException.class, site::step, "no advance over a half-applied change");
        site.restart();
        site.step();
        assertEquals(before, unitEnabled(site, ROOM_01, SiteOperationMatrix.ROOM_UNIT),
                "only a rebuild gives a site whose state is known again");
    }

    @Test
    void shouldStopTheSiteWhenAChangeFailsBeforeItIsMade() {
        RuntimeException cause = new IllegalStateException("refused at the edge");
        DatacenterSiteCoordinator site = site(new MutationProbe(false, cause));
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

        DatacenterSiteOperationException thrown = assertThrows(DatacenterSiteOperationException.class,
                () -> site.powerOffServer(ROOM_02, SiteOperationMatrix.SERVER));

        assertSame(cause, thrown.getCause());
        assertEquals(SiteOperationKind.SERVER_POWER_OFF, thrown.failure().operation());
        assertEquals(ROOM_02, thrown.failure().room());
        assertEquals(Optional.of(SiteOperationMatrix.SERVER), thrown.failure().server());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state(),
                "once the execution phase has been entered, the site cannot prove nothing changed");
        assertSame(published, site.lastSnapshot().orElseThrow());
    }

    // 3. Validation and execution are told apart by where the attempt was, not by what was thrown

    @Test
    void shouldTellTheTwoOutcomesApartForTheVerySameExceptionType() {
        DatacenterSiteCoordinator refusing = site(new MutationProbe());
        refusing.step();
        // A validation problem: the same IllegalStateException family, and the site carries on.
        SiteOperationRejectedException refused = assertThrows(SiteOperationRejectedException.class,
                () -> refusing.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-NOWHERE", true));
        assertTrue(refused instanceof IllegalStateException, "the refusal is an IllegalStateException");
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, refusing.state());
        assertTrue(refusing.lastOperationFailure().isEmpty(), "and records no failure");
        assertEquals(2L, refusing.step().index(), "the site goes on advancing");

        DatacenterSiteCoordinator failing = site(
                new MutationProbe(false, new IllegalStateException("same type, other phase")));
        failing.step();
        assertThrows(DatacenterSiteOperationException.class,
                () -> failing.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));
        assertEquals(DatacenterSiteCoordinator.State.FAILED, failing.state(),
                "same exception type, opposite outcome, because the phase is what decides");
    }

    @Test
    void shouldLetAnErrorPropagateUntouched() {
        DatacenterSiteCoordinator site = site(new SiteOperationObserver() {
            @Override
            public void beforeMutation(SiteOperationKind operation, RoomCode room) {
                throw new StackOverflowError("not a RuntimeException");
            }
        });
        site.step();

        assertThrows(StackOverflowError.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));
        assertTrue(site.lastOperationFailure().isEmpty(),
                "an Error is not caught, wrapped or diagnosed here");
    }

    // 4. A stopped site refuses everything that would change it

    @Test
    void shouldRefuseEveryOrderAndEveryAdvanceOnceAnOperationHasFailed() {
        DatacenterSiteCoordinator site = site(
                new MutationProbe(true, new IllegalStateException("stop here")));
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        assertThrows(DatacenterSiteOperationException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));
        SiteOperationFailure diagnosis = site.lastOperationFailure().orElseThrow();

        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, ROOM_01), operation.name()).rejection();
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
        }
        assertThrows(IllegalStateException.class, site::step);

        assertSame(diagnosis, site.lastOperationFailure().orElseThrow(),
                "a rejected call is not an attempt and replaces no diagnosis");
        assertSame(published, site.lastSnapshot().orElseThrow());
        assertEquals(1L, site.lastCompletedTick().index());

        // And the history of the run is exactly as the last confirmed tick left it.
        assertEquals(1L, site.history().lastRecordedTickIndex(), "no tick was recorded over it");
        assertEquals(1, site.history().fullSize(), "no entry was added and none was dropped");
    }

    @Test
    void shouldComeBackFromAFailedOperationOnlyThroughARestart() {
        DatacenterSiteCoordinator site = site(
                new MutationProbe(true, new IllegalStateException("stop here")));
        site.step();
        assertThrows(DatacenterSiteOperationException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true));

        site.restart();

        assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
        assertTrue(site.lastOperationFailure().isEmpty(), "a successful rebuild clears the diagnosis");
        assertEquals(Optional.empty(), site.lastSnapshot(), "and takes the publication to the origin");
        assertEquals(1L, site.step().index(), "the first confirmation of the new run is 1");
    }

    // 5. The whole matrix against every state the site can be in

    @Test
    void shouldAcceptEveryOrderWhileReadyAndWhileActive() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.accepted()) {
            DatacenterSiteCoordinator ready = site(new MutationProbe());
            operation.run(ready, ROOM_01);
            assertEquals(DatacenterSiteCoordinator.State.READY, ready.state(), operation.name());

            DatacenterSiteCoordinator active = site(new MutationProbe());
            active.step();
            operation.run(active, ROOM_01);
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, active.state(), operation.name());
            assertEquals(2L, active.step().index(), operation.name());
        }
    }

    @Test
    void shouldRefuseEveryOrderOnAClosedSite() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            DatacenterSiteCoordinator site = site(new MutationProbe());
            site.step();
            site.close();

            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, ROOM_01), operation.name()).rejection();

            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            operation.assertEchoes(rejection, ROOM_01);
        }
    }

    @Test
    void shouldRefuseEveryOrderOnASiteThatFailedToAdvance() {
        for (SiteOperationMatrix operation : SiteOperationMatrix.all()) {
            DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                    new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                    new SitePublicationObserver() {
                        @Override
                        public void beforeAssembly(SimulationTick tick) {
                            throw new IllegalStateException("assembly refused");
                        }
                    });
            assertThrows(DatacenterSiteCoordinationException.class, site::step, operation.name());
            SiteStepFailure diagnosis = site.lastFailure().orElseThrow();

            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> operation.run(site, ROOM_01), operation.name()).rejection();

            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(), operation.name());
            assertSame(diagnosis, site.lastFailure().orElseThrow(), operation.name());
            assertTrue(site.lastOperationFailure().isEmpty(),
                    operation.name() + ": a refusal records no operation failure");
        }
    }

    // 6. Reentrancy: from inside an advance and from inside a rebuild

    @Test
    void shouldRefuseEveryOrderFromInsideAnAdvanceAndStillFinishThatAdvance() {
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
                            } catch (RuntimeException rejected) {
                                seen.set(rejected);
                            }
                        }
                    });
            self.set(site);

            site.step();

            SiteOperationRejectedException rejected = assertThrows(
                    SiteOperationRejectedException.class, () -> {
                        throw seen.get();
                    }, operation.name());
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejected.rejection().reason(),
                    operation.name());
            assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state(),
                    operation.name() + ": a swallowed rejection lets the advance finish");
            assertEquals(1L, site.lastCompletedTick().index(), operation.name());
            assertEquals(2L, site.step().index(),
                    operation.name() + ": and the guard was released by the outer advance alone");
        }
    }

    @Test
    void shouldFailTheOuterAdvanceWhenTheRejectionIsLetEscape() {
        AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                new SitePublicationObserver() {
                    private boolean fired;

                    @Override
                    public void beforeAssembly(SimulationTick tick) {
                        if (fired) return;
                        fired = true;
                        self.get().setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);
                    }
                });
        self.set(site);

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, site::step);

        assertTrue(thrown.getCause() instanceof SiteOperationRejectedException,
                "the rejection travelled out as the cause of the failing stage");
        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, thrown.failure().phase(),
                "and the advance failed in the stage it was really in, unchanged by MS07");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
        assertEquals(0L, site.lastCompletedTick().index(), "no tick was confirmed");
        assertTrue(site.lastOperationFailure().isEmpty(),
                "a refused order is not an operation failure, wherever it was refused from");
    }

    @Test
    void shouldRefuseEveryOrderFromInsideARebuildAndStillFinishThatRebuild() {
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
                            } catch (RuntimeException rejected) {
                                seen.set(rejected);
                            }
                        }
                    });
            self.set(site);

            site.restart();

            SiteOperationRejectedException rejected = assertThrows(
                    SiteOperationRejectedException.class, () -> {
                        throw seen.get();
                    }, operation.name());
            assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejected.rejection().reason(),
                    operation.name());
            assertEquals(DatacenterSiteCoordinator.State.READY, site.state(), operation.name());
            assertEquals(1L, site.step().index(), operation.name());
        }
    }

    @Test
    void shouldRefuseAnythingStartedFromInsideTheExecutionOfAnOrder() {
        AtomicReference<DatacenterSiteCoordinator> self = new AtomicReference<>();
        List<RuntimeException> seen = new ArrayList<>();
        DatacenterSiteCoordinator site = site(new SiteOperationObserver() {
            @Override
            public void beforeMutation(SiteOperationKind operation, RoomCode room) {
                if (!seen.isEmpty()) return;
                for (Runnable nested : List.<Runnable>of(
                        () -> self.get().step(),
                        () -> self.get().restart(),
                        () -> self.get().powerOffServer(ROOM_02, SiteOperationMatrix.SERVER))) {
                    try {
                        nested.run();
                        seen.add(new IllegalArgumentException("a nested call was not refused"));
                    } catch (RuntimeException refused) {
                        seen.add(refused);
                    }
                }
            }
        });
        self.set(site);

        site.setRoomCoolingUnitEnabled(ROOM_01, SiteOperationMatrix.ROOM_UNIT, true);

        assertEquals(3, seen.size());
        for (RuntimeException refused : seen)
            assertTrue(refused instanceof IllegalStateException, refused.toString());
        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                ((SiteOperationRejectedException) seen.get(2)).rejection().reason(),
                "a nested order is refused like any other order on a site that is busy");
        assertEquals(DatacenterSiteCoordinator.State.READY, site.state(),
                "and the outer order completed, because only it releases its own guard");
        assertEquals(1L, site.step().index());
    }

    // 7. A refusal leaves the other rooms exactly as they were

    @Test
    void shouldLeaveEveryRoomUntouchedByARefusedOrder() {
        DatacenterSiteCoordinator intervened = site(new MutationProbe());
        DatacenterSiteCoordinator control = site(new MutationProbe());
        intervened.step();
        control.step();

        for (int tick = 2; tick <= 4; tick++) {
            assertThrows(SiteOperationRejectedException.class,
                    () -> intervened.setRoomCoolingUnitEnabled(ROOM_01, "SUPPLY-NOWHERE", true));
            assertThrows(SiteOperationRejectedException.class,
                    () -> intervened.powerOffServer(ROOM_02, new ServerLocation("C99", "R99", "S99")));
            intervened.step();
            control.step();
            for (RoomCode room : List.of(ROOM_01, ROOM_02))
                SingleRoomEquivalence.assertSameStep(capture(control, room), capture(intervened, room),
                        room.value() + ", tick " + tick);
        }
        assertFalse(intervened.lastOperationFailure().isPresent());
        assertNotSame(control, intervened);
    }
}

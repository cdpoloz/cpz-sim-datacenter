package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed site step and a failed rebuild report, end to end, on real sessions.
 *
 * <p>Three things come together here that are tested apart elsewhere: how far the captures got
 * ({@link SiteStepFailure#capturedRooms()}), a cause that cannot produce a message, and the guards
 * that keep an advance and a rebuild from being reentered. The last one is why they belong together:
 * reading the message of a cause runs <b>code this package does not own</b>, and it runs inside the
 * {@code catch} of an advance or the {@code try} of a rebuild, where the guard of that operation is
 * still held. That is the same shape as the reentrancy-during-restart case of MS05e, one layer deeper.
 *
 * <h2>What is evidence of what</h2>
 * <ul>
 *   <li><b>Real execution.</b> Everything in this class drives a real coordinator over real sessions,
 *       with rooms declared out of alphabetical order, through the observers the site already has. No
 *       observer is added, no session is exposed and the coordinator is not changed to reach any of
 *       it.</li>
 *   <li><b>Induced before the operation.</b> A capture or an assembly is made to fail from
 *       {@link SitePublicationObserver}, which runs <em>immediately before</em> the operation it
 *       announces, with the attempt already standing in that phase. So {@code beforeCapture} naming a
 *       room proves an attempt was <em>announced</em> for it, never that it finished: the room it
 *       names is precisely the one whose capture was not obtained. The contrast between the announced
 *       order and {@code capturedRooms()} is asserted explicitly below.</li>
 *   <li><b>Not reachable here.</b> {@code ROOM_READINESS_CHECK}, {@code RETURNED_TICK_CHECK} and
 *       {@code ROOM_CLOCK_CHECK} cannot be induced without changing the coordinator. They are covered
 *       by direct construction in {@code SiteStepFailureCaptureProgressTest}; that evidence is cited,
 *       not re-run, and it is weaker by exactly that much.</li>
 * </ul>
 *
 * @author CPZ
 */
class SiteFailureDiagnosisIntegrationTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);

    /** Declared Z, M, A: not alphabetical, and the order both traversals must follow. */
    private static final RoomCode ROOM_Z = new RoomCode("ROOM-Z");
    private static final RoomCode ROOM_M = new RoomCode("ROOM-M");
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");
    private static final List<RoomCode> DECLARED = List.of(ROOM_Z, ROOM_M, ROOM_A);

    // Probes

    /**
     * Records every publication stage the site announces, and fails one of them once.
     *
     * <p>The record is what the site <b>announced</b>, which is deliberately not the same thing as
     * what it completed: the stage that threw is in this list and is not a capture.
     */
    private static final class StageLog implements SitePublicationObserver {

        private final List<String> announced = new ArrayList<>();
        private final RoomCode failingCapture;
        private final long failingTick;
        private final boolean failAssembly;
        private final RuntimeException failure;
        private boolean fired;

        private StageLog(RoomCode failingCapture, long failingTick, boolean failAssembly,
                RuntimeException failure) {
            this.failingCapture = failingCapture;
            this.failingTick = failingTick;
            this.failAssembly = failAssembly;
            this.failure = failure;
        }

        static StageLog failingCapture(RoomCode room, long tick, RuntimeException failure) {
            return new StageLog(room, tick, false, failure);
        }

        static StageLog failingAssembly(long tick, RuntimeException failure) {
            return new StageLog(null, tick, true, failure);
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            announced.add("capture:" + room.value() + "@" + tick.index());
            if (room.equals(failingCapture) && tick.index() == failingTick) fire();
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            announced.add("assembly@" + tick.index());
            if (failAssembly && tick.index() == failingTick) fire();
        }

        private void fire() {
            if (fired) return;
            fired = true;
            throw failure;
        }

        List<String> announced() {
            return List.copyOf(announced);
        }
    }

    /**
     * A cause that tries to reenter the site once, from inside its own {@code getMessage()}.
     *
     * <p>That read happens while the operation that failed still holds its guard, so the nested call
     * must be rejected. It fires <b>once</b>, which is what keeps this a reentrancy test and not a
     * recursion: the nested call is turned away before it touches anything, so it diagnoses nothing
     * and never asks this exception for a message again.
     *
     * @param escape whether the rejection is let out of {@code getMessage()} or swallowed
     */
    private static final class ReentrantMessage extends RuntimeException {

        private final transient Runnable nested;
        private final boolean escape;
        private final String text;
        private transient RuntimeException rejection;
        private int reads;

        ReentrantMessage(String text, boolean escape, Runnable nested) {
            super((String) null);
            this.text = text;
            this.escape = escape;
            this.nested = nested;
        }

        @Override
        public String getMessage() {
            reads++;
            if (reads > 1) return text;
            try {
                nested.run();
            } catch (RuntimeException rejected) {
                rejection = rejected;
                if (escape) throw rejected;
            }
            return text;
        }

        /** What the nested call threw, or {@code null} if it was never attempted or never threw. */
        RuntimeException rejection() {
            return rejection;
        }

        int reads() {
            return reads;
        }
    }

    // Fixtures

    private static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    /** A room driven by utilization, so its numbers move and can be compared across runs. */
    private static DatacenterDefinition room(String roomCode) {
        DatacenterDefinition base = base();
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), 1.0f));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(),
                base.cooling(), DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    private static DatacenterSiteDefinition site() {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : List.of("ROOM-Z", "ROOM-M", "ROOM-A"))
            rooms.add(new RoomScopedDatacenterDefinition(room(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    /** A room with no coupled air model, which is what bounds a tick to one day. */
    private static DatacenterSiteDefinition uncoupledSite(String roomCode) {
        DatacenterDefinition base = base();
        DatacenterDefinition definition = new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.TEMPERATURE_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, null, null, base.alertPolicy());
        return new DatacenterSiteDefinition("Site",
                List.of(new RoomScopedDatacenterDefinition(definition)));
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    private static DatacenterSiteCoordinator coordinator(SitePublicationObserver observer) {
        return new DatacenterSiteCoordinator(site(), STEP, RoomSeedPolicy.of(1234L), observer);
    }

    private static DatacenterSiteCoordinationException failingStep(DatacenterSiteCoordinator site) {
        return assertThrows(DatacenterSiteCoordinationException.class, site::step);
    }

    /** Asserts identity without letting the framework render an exception that cannot be rendered. */
    private static void assertSameInstance(Object expected, Object actual, String message) {
        assertTrue(expected == actual, message);
    }

    /**
     * A complete, bit-exact dump of a site snapshot, field by field and in a stable order.
     *
     * <p>Same comparison the publication tests already use, so two dumps differ as soon as a single
     * bit of a {@code double} does. It is what makes "no number moved" a checkable claim.
     */
    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder text = new StringBuilder(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                text.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        text.append("electrical=").append(snapshot.operational().electrical()).append('\n');
        text.append("servers=").append(snapshot.operational().servers()).append('\n');
        text.append("cooling=").append(snapshot.operational().cooling()).append('\n');
        return text.toString();
    }

    // 1. Announced is not captured, before the first success and after a valid tick

    @Test
    void shouldAnnounceTheFailingCaptureWithoutCountingItAsOneOnTheFirstTick() {
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-M");
        StageLog stages = StageLog.failingCapture(ROOM_M, 1L, cause);
        DatacenterSiteCoordinator coordinator = coordinator(stages);

        SiteStepFailure failure = failingStep(coordinator).failure();

        // What the site announced includes the attempt that threw; what it captured does not.
        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1"), stages.announced(),
                "ROOM-A was never announced and the assembly was never reached");
        assertEquals(List.of(ROOM_Z), failure.capturedRooms(),
                "the announced attempt on ROOM-M is not a capture of ROOM-M");
        assertEquals(2, stages.announced().size());
        assertEquals(1, failure.capturedRooms().size(),
                "one fewer than announced: the failing one does not count");
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(DECLARED, failure.completedRooms(), "all three advanced, in declaration order");
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "nothing was published");
    }

    @Test
    void shouldAnnounceTheFailingCaptureWithoutCountingItAsOneAfterAValidTick() {
        IllegalStateException cause = new IllegalStateException("capture refused in ROOM-A");
        StageLog stages = StageLog.failingCapture(ROOM_A, 2L, cause);
        DatacenterSiteCoordinator coordinator = coordinator(stages);

        assertEquals(tickAt(1), coordinator.step());
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();
        String whenTaken = dump(published);

        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1",
                        "capture:ROOM-Z@2", "capture:ROOM-M@2", "capture:ROOM-A@2"),
                stages.announced(), "tick 1 completed both traversals; tick 2 stopped on the last room");
        assertEquals(List.of(ROOM_Z, ROOM_M), failure.capturedRooms(),
                "the last declared room was announced but never captured");
        assertEquals(Optional.of(ROOM_A), failure.room());
        assertEquals(tickAt(1), failure.lastCompletedTick());
        assertEquals(Optional.of(tickAt(2)), failure.targetTick());

        assertSame(published, coordinator.lastSnapshot().orElseThrow(), "tick 1 is still the published one");
        assertEquals(whenTaken, dump(published), "and it says exactly what it said");
        assertEquals(tickAt(1), coordinator.lastCompletedTick());
    }

    @Test
    void shouldReportEveryRoomCapturedWhenTheAssemblyIsWhatFails() {
        IllegalStateException cause = new IllegalStateException("the candidate does not aggregate");
        StageLog stages = StageLog.failingAssembly(2L, cause);
        DatacenterSiteCoordinator coordinator = coordinator(stages);

        assertEquals(tickAt(1), coordinator.step());
        SiteStepFailure failure = failingStep(coordinator).failure();

        assertEquals(List.of("capture:ROOM-Z@1", "capture:ROOM-M@1", "capture:ROOM-A@1", "assembly@1",
                        "capture:ROOM-Z@2", "capture:ROOM-M@2", "capture:ROOM-A@2", "assembly@2"),
                stages.announced(), "the three captures of tick 2 were announced before the assembly");
        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, failure.phase());
        assertEquals(Optional.empty(), failure.room(),
                "a global failure is not attributed to any one room");
        assertEquals(DECLARED, failure.capturedRooms(),
                "here the announced captures and the obtained ones do coincide");
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
    }

    // 2. A sequence of failures: two diagnoses, kept apart and kept current

    @Test
    void shouldKeepBothDiagnosesThroughASequenceOfFailuresAndClearThemOnlyOnRecovery() {
        IllegalStateException advanceCause = new IllegalStateException("capture refused in ROOM-M");
        IllegalStateException firstRestart = new IllegalStateException("the sessions cannot be built");
        IllegalStateException secondRestart = new IllegalStateException("the candidate is inconsistent");
        SequencedFailures observer =
                new SequencedFailures(advanceCause, firstRestart, secondRestart);
        DatacenterSiteCoordinator coordinator = coordinator(observer);
        DatacenterSiteCoordinator untouched = coordinator(StageLog.failingCapture(ROOM_M, 99L,
                new IllegalStateException("never fires")));

        // a) the advance fails and records its diagnosis
        SiteStepFailure advance = failingStep(coordinator).failure();
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, advance.phase());
        assertEquals(List.of(ROOM_Z), advance.capturedRooms());

        // b) a rejected step() is not an attempt and replaces nothing
        for (int i = 0; i < 2; i++) {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, coordinator::step);
            assertNotEquals(DatacenterSiteCoordinationException.class, rejected.getClass(),
                    "a rejection produces no coordination exception");
            assertSame(advance, coordinator.lastFailure().orElseThrow(), "rejection " + i);
            assertTrue(coordinator.lastRestartFailure().isEmpty(), "and records no restart failure");
        }

        // c) a restart that fails from FAILED preserves the advance diagnosis
        assertSame(firstRestart, assertThrows(IllegalStateException.class, coordinator::restart));
        SiteRestartFailure first = coordinator.lastRestartFailure().orElseThrow();
        assertSame(advance, coordinator.lastFailure().orElseThrow(),
                "the advance diagnosis is the same instance it was");
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, first.phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, first.previousState());

        // d) a second failed restart records its own phase and does not go stale
        assertSame(secondRestart, assertThrows(IllegalStateException.class, coordinator::restart));
        SiteRestartFailure second = coordinator.lastRestartFailure().orElseThrow();
        assertNotSame(first, second, "the preceding restart diagnosis did not stay current");
        assertEquals(SiteRestartFailurePhase.VERIFICATION, second.phase(),
                "the phase this restart really failed in");
        assertSame(advance, coordinator.lastFailure().orElseThrow(), "still untouched");

        // e) the references the caller kept are values, and they are not views
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, first.phase(), "the first still says ASSEMBLY");
        assertEquals(Optional.of("the sessions cannot be built"), first.causeMessage());
        assertEquals(List.of(ROOM_Z), advance.capturedRooms());
        assertEquals(DECLARED, advance.completedRooms());
        assertThrows(UnsupportedOperationException.class, () -> advance.capturedRooms().add(ROOM_A));
        assertThrows(UnsupportedOperationException.class, () -> advance.completedRooms().clear());
        assertThrows(UnsupportedOperationException.class, () -> advance.pendingRooms().add(ROOM_Z));

        // f) another coordinator built from the same arguments is untouched by all of it
        assertEquals(DatacenterSiteCoordinator.State.READY, untouched.state());
        assertTrue(untouched.lastFailure().isEmpty());
        assertTrue(untouched.lastRestartFailure().isEmpty());
        assertEquals(tickAt(1), untouched.step(), "and it advances normally");

        // g) a successful restart clears both, empties the origin and allows a valid step
        coordinator.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick());
        assertEquals(Optional.empty(), coordinator.lastSnapshot(), "the origin publishes nothing");
        assertTrue(coordinator.lastFailure().isEmpty(), "both diagnoses are gone");
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(tickAt(1), coordinator.step());
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());

        // h) and the old references still say what they said, after all of it
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, advance.phase());
        assertEquals(List.of(ROOM_Z), advance.capturedRooms());
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, first.phase());
        assertEquals(SiteRestartFailurePhase.VERIFICATION, second.phase());
    }

    /** Fails the first capture of ROOM-M, then the first rebuild, then every later one. */
    private static final class SequencedFailures implements SitePublicationObserver {

        private final RuntimeException capture;
        private final RuntimeException firstRebuild;
        private final RuntimeException laterRebuilds;
        private boolean captureFired;
        private int rebuilds;

        SequencedFailures(RuntimeException capture, RuntimeException firstRebuild,
                RuntimeException laterRebuilds) {
            this.capture = capture;
            this.firstRebuild = firstRebuild;
            this.laterRebuilds = laterRebuilds;
        }

        @Override
        public void beforeCapture(RoomCode room, SimulationTick tick) {
            if (captureFired || !room.equals(ROOM_M)) return;
            captureFired = true;
            throw capture;
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            if (rebuilds == 0 && stage == SiteRestartFailurePhase.ASSEMBLY) {
                rebuilds++;
                throw firstRebuild;
            }
            if (rebuilds == 1 && stage == SiteRestartFailurePhase.VERIFICATION) {
                rebuilds++;
                throw laterRebuilds;
            }
        }
    }

    // 3. The guards still hold while the message of the cause is being read

    @Test
    void shouldRejectAnAdvanceAttemptedFromInsideTheMessageOfAFailingAdvance() {
        // getMessage() runs inside the catch of step(), where advancing is still true.
        ReentrantMessage[] box = new ReentrantMessage[1];
        DatacenterSiteCoordinator[] site = new DatacenterSiteCoordinator[1];
        box[0] = new ReentrantMessage("capture refused", false, () -> site[0].step());
        site[0] = coordinator(StageLog.failingCapture(ROOM_M, 1L, box[0]));

        DatacenterSiteCoordinationException thrown = failingStep(site[0]);
        ReentrantMessage hostile = box[0];

        assertEquals(1, hostile.reads(), "the message was read once, and no recursion followed");
        assertEquals(IllegalStateException.class, hostile.rejection().getClass(),
                "the nested advance was turned away");
        assertTrue(hostile.rejection().getMessage().contains("already advancing"),
                hostile.rejection().getMessage());
        assertNotEquals(DatacenterSiteCoordinationException.class, hostile.rejection().getClass(),
                "a rejection is not an attempt");

        // The outer attempt is unharmed: the message it swallowed was kept and the cause is intact.
        assertSameInstance(hostile, thrown.getCause(), "the original cause");
        SiteStepFailure failure = thrown.failure();
        assertEquals(Optional.of("capture refused"), failure.causeMessage());
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(List.of(ROOM_Z), failure.capturedRooms());
        assertSame(failure, site[0].lastFailure().orElseThrow(), "and the diagnosis was recorded");
        assertRecovers(site[0]);
    }

    @Test
    void shouldRejectARestartAttemptedFromInsideTheMessageOfAFailingAdvance() {
        ReentrantMessage[] box = new ReentrantMessage[1];
        DatacenterSiteCoordinator[] site = new DatacenterSiteCoordinator[1];
        box[0] = new ReentrantMessage("capture refused", false, () -> site[0].restart());
        site[0] = coordinator(StageLog.failingCapture(ROOM_M, 1L, box[0]));

        DatacenterSiteCoordinationException thrown = failingStep(site[0]);

        assertEquals(1, box[0].reads());
        assertTrue(box[0].rejection().getMessage().contains("cannot be restarted while it is advancing"),
                box[0].rejection().getMessage());
        assertSameInstance(box[0], thrown.getCause(), "the original cause");
        assertEquals(Optional.of("capture refused"), thrown.failure().causeMessage());
        assertRecovers(site[0]);
    }

    @Test
    void shouldRejectBothOperationsAttemptedFromInsideTheMessageOfAFailingRestart() {
        // getMessage() runs inside restartFailed(), where restarting is still true.
        ReentrantMessage[] advance = new ReentrantMessage[1];
        DatacenterSiteCoordinator[] first = new DatacenterSiteCoordinator[1];
        advance[0] = new ReentrantMessage("the sessions cannot be built", false, () -> first[0].step());
        first[0] = coordinator(restartFailingWith(SiteRestartFailurePhase.ASSEMBLY, advance[0]));

        assertSameInstance(advance[0], assertThrows(ReentrantMessage.class, first[0]::restart),
                "the original, unwrapped");
        assertEquals(1, advance[0].reads());
        assertTrue(advance[0].rejection().getMessage().contains("being restarted"),
                advance[0].rejection().getMessage());
        SiteRestartFailure recorded = first[0].lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, recorded.phase());
        assertEquals(Optional.of("the sessions cannot be built"), recorded.causeMessage());

        ReentrantMessage[] rebuild = new ReentrantMessage[1];
        DatacenterSiteCoordinator[] second = new DatacenterSiteCoordinator[1];
        rebuild[0] = new ReentrantMessage("the candidate is inconsistent", false,
                () -> second[0].restart());
        second[0] = coordinator(restartFailingWith(SiteRestartFailurePhase.VERIFICATION, rebuild[0]));

        assertSameInstance(rebuild[0], assertThrows(ReentrantMessage.class, second[0]::restart),
                "the original, unwrapped");
        assertEquals(1, rebuild[0].reads());
        assertTrue(rebuild[0].rejection().getMessage().contains("already being restarted"),
                rebuild[0].rejection().getMessage());
        assertEquals(SiteRestartFailurePhase.VERIFICATION,
                second[0].lastRestartFailure().orElseThrow().phase());
    }

    @Test
    void shouldKeepTheDiagnosisWhenTheNestedRejectionEscapesFromTheMessage() {
        // The rejection is let out of getMessage(), so the read fails. An unreadable message is an
        // absent message; it is not an absent diagnosis, and it does not become the cause.
        ReentrantMessage[] box = new ReentrantMessage[1];
        DatacenterSiteCoordinator[] site = new DatacenterSiteCoordinator[1];
        box[0] = new ReentrantMessage("never returned", true, () -> site[0].step());
        site[0] = coordinator(StageLog.failingCapture(ROOM_A, 1L, box[0]));

        DatacenterSiteCoordinationException thrown = failingStep(site[0]);
        SiteStepFailure failure = thrown.failure();

        assertEquals(1, box[0].reads(), "one read, one rejection, no recursion");
        assertSameInstance(box[0], thrown.getCause(),
                "the rejection did not take the place of the cause");
        assertEquals(ReentrantMessage.class, failure.causeType());
        assertEquals(Optional.empty(), failure.causeMessage(), "unreadable, therefore absent");
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(List.of(ROOM_Z, ROOM_M), failure.capturedRooms(),
                "the progress of the captures survived the whole thing");
        assertSame(failure, site[0].lastFailure().orElseThrow());
        assertRecovers(site[0]);
    }

    /** Fails one rebuild stage with this cause, the first time that stage is entered. */
    private static SitePublicationObserver restartFailingWith(SiteRestartFailurePhase stage,
            RuntimeException failure) {
        return new SitePublicationObserver() {

            private boolean fired;

            @Override
            public void beforeRestartStage(SiteRestartFailurePhase entering) {
                if (fired || entering != stage) return;
                fired = true;
                throw failure;
            }
        };
    }

    /** A site stopped by a one-shot failure rebuilds and advances again, exactly as any other. */
    private static void assertRecovers(DatacenterSiteCoordinator coordinator) {
        coordinator.restart();
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertTrue(coordinator.lastFailure().isEmpty(), "a successful restart clears the diagnosis");
        assertTrue(coordinator.lastRestartFailure().isEmpty());
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
        assertEquals(tickAt(1), coordinator.step(), "and the site advances again");
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());
    }

    // 4. The phase before any room is touched, and no effect on anything that works

    @Test
    void shouldReportNoCaptureProgressWhenTheTargetOverflowsWithoutFabricatingATarget() {
        // The boundary itself is covered by
        // DatacenterSiteCoordinatorIntegrationTest.shouldDiagnoseTargetPreparationWhenTheElapsedTimeWouldOverflow;
        // what this adds is that the progress of the captures is empty and no target was invented.
        Duration huge = Duration.ofSeconds(Long.MAX_VALUE / 2 + 1);
        RoomCode only = new RoomCode("ROOM-X");
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(uncoupledSite("ROOM-X"), huge, RoomSeedPolicy.of(1234L));

        coordinator.step();
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();

        DatacenterSiteCoordinationException thrown = failingStep(coordinator);
        SiteStepFailure failure = thrown.failure();

        assertEquals(SiteStepFailurePhase.TARGET_PREPARATION, failure.phase());
        assertEquals(ArithmeticException.class, failure.causeType());
        assertEquals(Optional.empty(), failure.targetTick(), "no target was fabricated");
        assertEquals(Optional.empty(), failure.room());
        assertEquals(List.of(), failure.completedRooms());
        assertEquals(List.of(only), failure.pendingRooms());
        assertEquals(List.of(), failure.capturedRooms(), "nothing was captured, and none is implied");
        assertFalse(failure.describe().contains("captured"),
                "a phase before capturing says nothing about captures: " + failure.describe());
        assertSame(published, coordinator.lastSnapshot().orElseThrow(),
                "an attempt that never started keeps the whole published pair");
    }

    @Test
    void shouldLeaveTheNumbersOfAHealthySiteExactlyWhereTheyWere() {
        // Four confirmed ticks on a site that never fails, next to the same four on a site whose
        // observer only watches. Nothing of this milestone runs on a successful tick, so the two must
        // produce the same values, and the publication and the rebuild must behave as before.
        StageLog watching = StageLog.failingCapture(ROOM_Z, -1L, new IllegalStateException("never"));
        DatacenterSiteCoordinator observed = coordinator(watching);
        DatacenterSiteCoordinator plain =
                new DatacenterSiteCoordinator(site(), STEP, RoomSeedPolicy.of(1234L));

        List<String> observedDumps = new ArrayList<>();
        List<String> plainDumps = new ArrayList<>();
        for (long index = 1; index <= 4; index++) {
            assertEquals(tickAt(index), observed.step());
            assertEquals(tickAt(index), plain.step());
            observedDumps.add(dump(observed.lastSnapshot().orElseThrow()));
            plainDumps.add(dump(plain.lastSnapshot().orElseThrow()));
            assertTrue(observed.lastFailure().isEmpty(), "no diagnosis on a confirmed tick " + index);
            assertTrue(observed.lastRestartFailure().isEmpty());
        }

        assertEquals(plainDumps, observedDumps, "observing changes no number");
        assertEquals(4, observedDumps.size());
        assertNotEquals(observedDumps.get(0), observedDumps.get(3), "and the site really moved");
        assertEquals(DECLARED, List.copyOf(observed.lastSnapshot().orElseThrow().rooms().keySet()),
                "declaration order, still not alphabetical");

        // The rebuild still rebuilds, and the run after it reproduces the run before it.
        observed.restart();
        assertEquals(Optional.empty(), observed.lastSnapshot());
        List<String> again = new ArrayList<>();
        for (long index = 1; index <= 4; index++) {
            assertEquals(tickAt(index), observed.step());
            again.add(dump(observed.lastSnapshot().orElseThrow()));
        }
        assertEquals(observedDumps, again, "a rebuilt site replays the same four ticks");
    }
}

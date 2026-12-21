package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cause that cannot say what went wrong must not be allowed to hide itself.
 *
 * <p>Both diagnoses keep the <b>message</b> of the original exception, which means both ask it for one.
 * A {@link RuntimeException} is free to throw from its own {@code getMessage()}, and when it does, that
 * secondary failure is raised in the middle of building a diagnosis: it escapes in place of the
 * original, the field that should hold the diagnosis is never written, and the site ends up
 * {@code FAILED} saying nothing, or saying something stale. An absent message is not an absent
 * diagnosis, and these tests hold the two apart.
 *
 * <h2>Reading these tests</h2>
 * <p>The hostile exception is hostile to the test framework too: {@link Throwable#toString()} goes
 * through {@code getMessage()}, so anything that renders it throws. Identity against a hostile instance
 * is therefore asserted with {@code assertTrue(a == b, ...)} rather than {@code assertSame}, whose
 * failure message would render both sides. The probe deliberately does <b>not</b> override
 * {@code toString()}: doing so would hide the very hazard these tests exist to pin down.
 *
 * <p>Everything is driven through real sessions and the observers the site already has. No observer is
 * added and the coordinator is not changed to make any of this reachable.
 *
 * @author CPZ
 */
class DatacenterSiteCoordinatorHostileCauseTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);

    /** Declared out of alphabetical order: Z, M, A is the order both traversals follow. */
    private static final RoomCode ROOM_Z = new RoomCode("ROOM-Z");
    private static final RoomCode ROOM_M = new RoomCode("ROOM-M");
    private static final RoomCode ROOM_A = new RoomCode("ROOM-A");

    // Probes

    /**
     * A failure that throws a distinguishable instance of its own from {@code getMessage()}.
     *
     * <p>It counts the reads, so a test can tell a message that was read once from one that is being
     * asked for again every time somebody looks at the diagnosis. It holds the secondary instance only
     * so the test can check identity against it; nothing of the production path is allowed to.
     */
    private static final class HostileCause extends RuntimeException {

        private final transient RuntimeException secondary;
        private int reads;

        HostileCause(RuntimeException secondary) {
            super((String) null);
            this.secondary = secondary;
        }

        @Override
        public String getMessage() {
            reads++;
            throw secondary;
        }

        int reads() {
            return reads;
        }
    }

    /** A failure that counts how many times its perfectly ordinary message is read. */
    private static final class CountingCause extends RuntimeException {

        private int reads;

        CountingCause(String message) {
            super(message);
        }

        @Override
        public String getMessage() {
            reads++;
            return super.getMessage();
        }

        int reads() {
            return reads;
        }
    }

    /** Fails one capture, or the assembly, at the real point where it is about to happen. */
    private record FailingStage(RoomCode capture, boolean assembly, RuntimeException failure)
            implements SitePublicationObserver {

        static FailingStage beforeCaptureOf(RoomCode room, RuntimeException failure) {
            return new FailingStage(room, false, failure);
        }

        static FailingStage beforeAssembly(RuntimeException failure) {
            return new FailingStage(null, true, failure);
        }

        @Override
        public void beforeCapture(RoomCode capturing, SimulationTick tick) {
            if (capturing.equals(capture)) throw failure;
        }

        @Override
        public void beforeAssembly(SimulationTick tick) {
            if (assembly) throw failure;
        }
    }

    /** Fails one rebuild stage, from inside the stage it announces. */
    private static final class FailingRestart implements SitePublicationObserver {

        private final SiteRestartFailurePhase first;
        private final RuntimeException firstFailure;
        private final SiteRestartFailurePhase second;
        private final RuntimeException secondFailure;
        private boolean firstFired;

        private FailingRestart(SiteRestartFailurePhase first, RuntimeException firstFailure,
                SiteRestartFailurePhase second, RuntimeException secondFailure) {
            this.first = first;
            this.firstFailure = firstFailure;
            this.second = second;
            this.secondFailure = secondFailure;
        }

        static FailingRestart at(SiteRestartFailurePhase stage, RuntimeException failure) {
            return new FailingRestart(stage, failure, null, null);
        }

        /** Fails the first rebuild in one stage and every later one in another. */
        static FailingRestart thenAt(SiteRestartFailurePhase first, RuntimeException firstFailure,
                SiteRestartFailurePhase second, RuntimeException secondFailure) {
            return new FailingRestart(first, firstFailure, second, secondFailure);
        }

        @Override
        public void beforeRestartStage(SiteRestartFailurePhase stage) {
            if (!firstFired) {
                if (stage != first) return;
                firstFired = true;
                throw firstFailure;
            }
            if (second != null && stage == second) throw secondFailure;
        }
    }

    // Fixtures

    private static DatacenterDefinition room(String roomCode) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
    }

    private static DatacenterSiteDefinition site() {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : List.of("ROOM-Z", "ROOM-M", "ROOM-A"))
            rooms.add(new RoomScopedDatacenterDefinition(room(code)));
        return new DatacenterSiteDefinition("Site", rooms);
    }

    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    private static DatacenterSiteCoordinator coordinator(SitePublicationObserver observer) {
        return new DatacenterSiteCoordinator(site(), STEP, RoomSeedPolicy.of(1234L), observer);
    }

    /** Asserts identity without letting the framework render a hostile instance. */
    private static void assertSameInstance(Object expected, Object actual, String message) {
        assertTrue(expected == actual, message);
    }

    private static void assertSameInstance(Object expected, Object actual) {
        assertSameInstance(expected, actual, "the same instance");
    }

    // 1. Advancing: a capture whose cause cannot produce a message

    @Test
    void shouldKeepTheOriginalCauseWhenACaptureFailsWithAnUnreadableMessage() {
        IllegalStateException secondary = new IllegalStateException("getMessage() is broken too");
        HostileCause hostile = new HostileCause(secondary);
        DatacenterSiteCoordinator coordinator = coordinator(FailingStage.beforeCaptureOf(ROOM_M, hostile));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);

        // The secondary neither escaped nor replaced anything.
        assertSameInstance(hostile, thrown.getCause(), "the original cause, wrapped exactly once");
        assertFalse(thrown.getCause() instanceof IllegalStateException,
                "the secondary failure did not take the place of the cause");
        assertEquals(0, hostile.getSuppressed().length, "nothing was attached to the cause");

        SiteStepFailure failure = thrown.failure();
        assertSame(failure, coordinator.lastFailure().orElseThrow(),
                "the diagnosis exists and is the very one the exception carries");
        assertEquals(HostileCause.class, failure.causeType());
        assertEquals(Optional.empty(), failure.causeMessage(),
                "an unreadable message is an absent message, not an absent diagnosis");
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(Optional.of(tickAt(1)), failure.targetTick());
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.completedRooms());
        assertEquals(List.of(), failure.pendingRooms());
        assertEquals(List.of(ROOM_Z), failure.capturedRooms());

        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "nothing was published");
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
    }

    @Test
    void shouldKeepTheOriginalCauseWhenTheAssemblyFailsWithAnUnreadableMessage() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = coordinator(FailingStage.beforeAssembly(hostile));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure failure = thrown.failure();

        assertSameInstance(hostile, thrown.getCause(), "the original cause of a global failure");
        assertEquals(HostileCause.class, failure.causeType());
        assertEquals(Optional.empty(), failure.causeMessage());
        assertEquals(SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY, failure.phase());
        assertEquals(Optional.empty(), failure.room(), "a global failure still names no room");
        assertEquals(List.of(ROOM_Z, ROOM_M, ROOM_A), failure.capturedRooms());
        assertSame(failure, coordinator.lastFailure().orElseThrow());
    }

    @Test
    void shouldKeepTheOriginalCauseWhenARoomFailsWithAnUnreadableMessageWhileItRuns() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site(), STEP,
                RoomSeedPolicy.of(1234L), (room, tick) -> {
                    if (room.equals(ROOM_M)) throw hostile;
                });

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure failure = thrown.failure();

        assertSameInstance(hostile, thrown.getCause(), "the original cause of a room that threw");
        assertEquals(SiteStepFailurePhase.ROOM_EXECUTION, failure.phase());
        assertEquals(Optional.of(ROOM_M), failure.room());
        assertEquals(List.of(ROOM_Z), failure.completedRooms());
        assertEquals(List.of(ROOM_A), failure.pendingRooms());
        assertEquals(List.of(), failure.capturedRooms());
        assertEquals(Optional.empty(), failure.causeMessage());
    }

    // 2. Rebuilding: the same cause, the other path

    @Test
    void shouldDiagnoseARestartThatFailsAssemblingWithAnUnreadableMessage() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator =
                coordinator(FailingRestart.at(SiteRestartFailurePhase.ASSEMBLY, hostile));

        RuntimeException thrown = assertThrows(HostileCause.class, coordinator::restart);

        assertSameInstance(hostile, thrown, "a failed restart propagates the original, unwrapped");
        assertFalse(thrown instanceof DatacenterSiteCoordinationException,
                "a failed restart is not a failed advance");
        assertEquals(0, hostile.getSuppressed().length);

        SiteRestartFailure failure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, failure.phase());
        assertEquals(DatacenterSiteCoordinator.State.READY, failure.previousState(),
                "the state the restart was asked from");
        assertEquals(tickAt(0), failure.lastCompletedTick());
        assertEquals(HostileCause.class, failure.causeType());
        assertEquals(Optional.empty(), failure.causeMessage());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, coordinator.state());
        assertTrue(coordinator.lastFailure().isEmpty(), "no advance had failed");
    }

    @Test
    void shouldDiagnoseARestartThatFailsVerifyingWithAnUnreadableMessage() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator =
                coordinator(FailingRestart.at(SiteRestartFailurePhase.VERIFICATION, hostile));

        coordinator.step();
        RuntimeException thrown = assertThrows(HostileCause.class, coordinator::restart);

        assertSameInstance(hostile, thrown, "the original, unwrapped");
        SiteRestartFailure failure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.VERIFICATION, failure.phase());
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, failure.previousState(),
                "it was asked for from a site that had advanced");
        assertEquals(tickAt(1), failure.lastCompletedTick());
        assertEquals(Optional.empty(), failure.causeMessage());
    }

    @Test
    void shouldKeepTheAdvanceDiagnosisWhenAHostileRestartFailsFromFailed() {
        IllegalStateException advanceCause = new IllegalStateException("capture refused in ROOM-M");
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site(), STEP,
                RoomSeedPolicy.of(1234L), new SitePublicationObserver() {

                    @Override
                    public void beforeCapture(RoomCode capturing, SimulationTick tick) {
                        if (capturing.equals(ROOM_M)) throw advanceCause;
                    }

                    @Override
                    public void beforeRestartStage(SiteRestartFailurePhase stage) {
                        if (stage == SiteRestartFailurePhase.ASSEMBLY) throw hostile;
                    }
                });

        SiteStepFailure advanceFailure =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step).failure();

        RuntimeException thrown = assertThrows(HostileCause.class, coordinator::restart);

        assertSameInstance(hostile, thrown, "the original, unwrapped");
        assertSame(advanceFailure, coordinator.lastFailure().orElseThrow(),
                "a failed restart does not overwrite why the advance stopped");
        SiteRestartFailure restartFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, restartFailure.phase());
        assertEquals(DatacenterSiteCoordinator.State.FAILED, restartFailure.previousState());
        assertEquals(Optional.empty(), restartFailure.causeMessage());
    }

    @Test
    void shouldReplaceAPrecedingRestartDiagnosisWhenTheSecondFailureCannotProduceAMessage() {
        // The stale case: the first restart fails with an ordinary exception and records a diagnosis;
        // the second fails in another phase with a cause whose message cannot be read. If the second
        // diagnosis is never written, the coordinator keeps reporting the first one, which describes a
        // phase the second restart did not even fail in.
        IllegalStateException readable = new IllegalStateException("the sessions cannot be built");
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = coordinator(FailingRestart.thenAt(
                SiteRestartFailurePhase.ASSEMBLY, readable,
                SiteRestartFailurePhase.VERIFICATION, hostile));

        IllegalStateException first = assertThrows(IllegalStateException.class, coordinator::restart);
        assertSame(readable, first);
        SiteRestartFailure firstFailure = coordinator.lastRestartFailure().orElseThrow();
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, firstFailure.phase());
        assertEquals(Optional.of("the sessions cannot be built"), firstFailure.causeMessage());

        RuntimeException second = assertThrows(HostileCause.class, coordinator::restart);

        assertSameInstance(hostile, second, "the second original, unwrapped");
        SiteRestartFailure secondFailure = coordinator.lastRestartFailure().orElseThrow();
        assertFalse(secondFailure == firstFailure, "the preceding diagnosis did not survive as current");
        assertEquals(SiteRestartFailurePhase.VERIFICATION, secondFailure.phase(),
                "the phase the second restart really failed in");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, secondFailure.previousState(),
                "the second was asked for from a site the first had left FAILED");
        assertEquals(HostileCause.class, secondFailure.causeType());
        assertEquals(Optional.empty(), secondFailure.causeMessage());

        // And the first diagnosis is still a usable value in the hands of whoever kept it.
        assertEquals(SiteRestartFailurePhase.ASSEMBLY, firstFailure.phase());
        assertEquals(Optional.of("the sessions cannot be built"), firstFailure.causeMessage());
    }

    // 3. Null, empty, ordinary and unreadable, on both paths

    @Test
    void shouldTellTheFourKindsOfMessageApartWhenAdvancing() {
        assertEquals(Optional.empty(), advanceWith(new IllegalStateException()).causeMessage(),
                "a null message is absent");
        assertEquals(Optional.of(""), advanceWith(new IllegalStateException("")).causeMessage(),
                "an empty message is present and empty, which is not the same thing");
        assertEquals(Optional.of("capture refused"),
                advanceWith(new IllegalStateException("capture refused")).causeMessage());
        assertEquals(Optional.empty(),
                advanceWith(new HostileCause(new IllegalStateException("broken"))).causeMessage(),
                "an unreadable message is absent too");
    }

    @Test
    void shouldTellTheFourKindsOfMessageApartWhenRestarting() {
        assertEquals(Optional.empty(), restartWith(new IllegalStateException()).causeMessage());
        assertEquals(Optional.of(""), restartWith(new IllegalStateException("")).causeMessage());
        assertEquals(Optional.of("the sessions cannot be built"),
                restartWith(new IllegalStateException("the sessions cannot be built")).causeMessage());
        assertEquals(Optional.empty(),
                restartWith(new HostileCause(new IllegalStateException("broken"))).causeMessage());
    }

    /** Fails the capture of ROOM-M with this cause and returns the diagnosis of the attempt. */
    private static SiteStepFailure advanceWith(RuntimeException cause) {
        DatacenterSiteCoordinator coordinator = coordinator(FailingStage.beforeCaptureOf(ROOM_M, cause));
        SiteStepFailure failure =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step).failure();
        assertSame(failure, coordinator.lastFailure().orElseThrow(), "a diagnosis was recorded");
        return failure;
    }

    /** Fails the assembly stage of a rebuild with this cause and returns the diagnosis. */
    private static SiteRestartFailure restartWith(RuntimeException cause) {
        DatacenterSiteCoordinator coordinator =
                coordinator(FailingRestart.at(SiteRestartFailurePhase.ASSEMBLY, cause));
        assertThrows(RuntimeException.class, coordinator::restart);
        return coordinator.lastRestartFailure().orElseThrow();
    }

    // 4. The message is read once, and never asked for again

    @Test
    void shouldReadTheMessageOfAnAdvanceCauseExactlyOnceHoweverOftenTheDiagnosisIsRead() {
        CountingCause cause = new CountingCause("capture refused in ROOM-M");
        DatacenterSiteCoordinator coordinator = coordinator(FailingStage.beforeCaptureOf(ROOM_M, cause));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertEquals(1, cause.reads(), "the message is read once, while the diagnosis is built");

        for (int i = 0; i < 3; i++) {
            SiteStepFailure failure = coordinator.lastFailure().orElseThrow();
            assertEquals(Optional.of("capture refused in ROOM-M"), failure.causeMessage());
            failure.describe();
            thrown.getMessage();
        }

        assertEquals(1, cause.reads(), "reading the diagnosis never goes back to the cause");
    }

    @Test
    void shouldReadTheMessageOfAnUnreadableAdvanceCauseExactlyOnce() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = coordinator(FailingStage.beforeCaptureOf(ROOM_M, hostile));

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        assertEquals(1, hostile.reads(), "one attempt, not a retry and not a second strategy");

        for (int i = 0; i < 3; i++) {
            assertEquals(Optional.empty(), coordinator.lastFailure().orElseThrow().causeMessage());
            coordinator.lastFailure().orElseThrow().describe();
            thrown.getMessage();
        }

        assertEquals(1, hostile.reads(), "describing the failure never asks the cause again");
    }

    @Test
    void shouldReadTheMessageOfARestartCauseExactlyOnce() {
        CountingCause readable = new CountingCause("the sessions cannot be built");
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));

        DatacenterSiteCoordinator ordinary =
                coordinator(FailingRestart.at(SiteRestartFailurePhase.ASSEMBLY, readable));
        assertThrows(CountingCause.class, ordinary::restart);
        assertEquals(1, readable.reads());
        for (int i = 0; i < 3; i++) ordinary.lastRestartFailure().orElseThrow().describe();
        assertEquals(1, readable.reads(), "describing a restart failure never asks the cause again");

        DatacenterSiteCoordinator broken =
                coordinator(FailingRestart.at(SiteRestartFailurePhase.ASSEMBLY, hostile));
        assertThrows(HostileCause.class, broken::restart);
        assertEquals(1, hostile.reads());
        for (int i = 0; i < 3; i++) broken.lastRestartFailure().orElseThrow().describe();
        assertEquals(1, hostile.reads());
    }

    // 5. Recovery, with the previous pair kept by identity

    @Test
    void shouldRecoverWithTheSameCoordinatorAfterAnUnreadableCauseStoppedIt() {
        HostileCause hostile = new HostileCause(new IllegalStateException("getMessage() is broken too"));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(site(), STEP,
                RoomSeedPolicy.of(1234L), new SitePublicationObserver() {

                    private boolean fired;

                    @Override
                    public void beforeCapture(RoomCode capturing, SimulationTick tick) {
                        if (fired || !capturing.equals(ROOM_M) || tick.index() != 2L) return;
                        fired = true;
                        throw hostile;
                    }
                });

        assertEquals(tickAt(1), coordinator.step());
        DatacenterSiteSnapshot published = coordinator.lastSnapshot().orElseThrow();

        DatacenterSiteCoordinationException thrown =
                assertThrows(DatacenterSiteCoordinationException.class, coordinator::step);
        SiteStepFailure failure = thrown.failure();

        assertSameInstance(hostile, thrown.getCause());
        assertEquals(Optional.empty(), failure.causeMessage());
        assertEquals(tickAt(1), failure.lastCompletedTick());
        assertSame(published, coordinator.lastSnapshot().orElseThrow(),
                "the pair confirmed before the failure is the same instance");
        assertEquals(tickAt(1), coordinator.lastCompletedTick());

        coordinator.restart();

        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        assertEquals(tickAt(0), coordinator.lastCompletedTick(), "back at the origin");
        assertEquals(Optional.empty(), coordinator.lastSnapshot());
        assertTrue(coordinator.lastFailure().isEmpty(), "a successful restart clears both diagnoses");
        assertTrue(coordinator.lastRestartFailure().isEmpty());

        assertEquals(tickAt(1), coordinator.step(), "and the site advances again");
        assertEquals(1L, coordinator.lastSnapshot().orElseThrow().tick().index());

        // The diagnosis the caller kept is a value: it still says what it said.
        assertEquals(Optional.empty(), failure.causeMessage());
        assertEquals(SiteStepFailurePhase.ROOM_CAPTURE, failure.phase());
        assertEquals(1L, published.tick().index(), "and so is the snapshot it kept");
    }
}

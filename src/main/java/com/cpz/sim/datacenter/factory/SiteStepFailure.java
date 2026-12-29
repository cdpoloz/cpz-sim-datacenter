package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What is known about one failed site step attempt, as immutable values.
 *
 * <p>It is meant to be read <b>by field</b>. Everything a caller needs is a component of this record,
 * so nothing has to be parsed out of a message, and the message of the exception that carries it is for
 * a person to read, not for code to interpret.
 *
 * <h2>Absence is absence</h2>
 * <p>What was not known is reported as an empty {@link Optional} or an empty list. No tick, room code
 * or value is invented, and there are no sentinels: a failure while the target was still being computed
 * reports no target, not a zero one, and a failure that involves no particular room reports no room, not
 * an empty code. A cause whose message is {@code null} reports an empty message, which is not the same
 * as an empty string.
 *
 * <h2>Advancing, capturing, publishing</h2>
 * <p>Three different things, and the record keeps them apart. {@link #completedRooms()} is about the
 * <b>advancing</b> traversal alone; {@link #capturedRooms()} is about the <b>capturing</b> one, which
 * only starts once the first finished. Neither is a publication: a diagnosis exists because the attempt
 * failed, so nothing it describes ever reached a reader of the site.
 *
 * <h2>What it does not hold</h2>
 * <p>No {@link Throwable}: its stack trace and suppressed list are mutable, so only the type and the
 * message of the cause are kept here. The original exception stays reachable through
 * {@link DatacenterSiteCoordinationException#getCause()}. It holds no session, model, engine, source or
 * live clock either, and both room lists are copied on the way in and unmodifiable on the way out.
 *
 * @param phase where the attempt was, decided by the point of execution
 * @param lastCompletedTick last global tick confirmed before the attempt, which the failure leaves
 *        untouched
 * @param targetTick tick the attempt asked the rooms for, absent when it had not been computed yet
 * @param room room the failure is about, absent when no particular room is involved
 * @param completedRooms rooms that completed the advancing traversal of this attempt, in declaration
 *        order. It excludes {@code room} while the traversal is still running, and it includes it from
 *        {@link SiteStepFailurePhase#ROOM_CAPTURE} onwards, where every room already advanced and a
 *        later failure takes none of that away
 * @param pendingRooms rooms that did not run this attempt, in declaration order; it includes
 *        {@code room} only in {@link SiteStepFailurePhase#ROOM_READINESS_CHECK}, where no room ran, and
 *        it is empty once the advancing traversal completed
 * @param expectedTick tick a room was required to stand on, present only for a temporal disagreement
 * @param observedTick tick that room actually reported, present only for a temporal disagreement
 * @param causeType runtime type of the original exception
 * @param causeMessage message of the original exception, absent when it had none
 *
 * @author CPZ
 */
record SiteStepFailure(
        SiteStepFailurePhase phase,
        SimulationTick lastCompletedTick,
        Optional<SimulationTick> targetTick,
        Optional<RoomCode> room,
        List<RoomCode> completedRooms,
        List<RoomCode> pendingRooms,
        Optional<SimulationTick> expectedTick,
        Optional<SimulationTick> observedTick,
        Class<? extends RuntimeException> causeType,
        Optional<String> causeMessage
) {

    /**
     * Creates a diagnosis, copying the room lists defensively.
     *
     * @throws NullPointerException if any component, or any element of a room list, is {@code null}
     */
    SiteStepFailure {
        Objects.requireNonNull(phase, "phase cannot be null");
        Objects.requireNonNull(lastCompletedTick, "lastCompletedTick cannot be null");
        Objects.requireNonNull(targetTick, "targetTick cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(expectedTick, "expectedTick cannot be null");
        Objects.requireNonNull(observedTick, "observedTick cannot be null");
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
        completedRooms = List.copyOf(completedRooms);
        pendingRooms = List.copyOf(pendingRooms);
    }

    /**
     * Returns the rooms whose capture was already taken when the attempt failed, in declaration order.
     *
     * <p><b>Captures obtained, never a publication.</b> These rooms handed over the capture of the step
     * they had just completed, and that is all: the attempt failed, so no capture of this tick, partial
     * map or candidate snapshot was ever published, and a reader of the site still sees the previous
     * pair. This answers how far the second traversal got, not what anybody can observe.
     *
     * <p>Capturing starts only once <b>every</b> room advanced, so the five phases before
     * {@link SiteStepFailurePhase#ROOM_CAPTURE} report none, however many rooms advanced in them: a room
     * that advanced has not been captured. From there the progress is read off the components this
     * record already holds, because in both publication phases {@link #completedRooms()} is the whole
     * site in declaration order:
     * <ul>
     *   <li>{@link SiteStepFailurePhase#ROOM_CAPTURE} reports the rooms <b>before</b> the one it names.
     *       The named room is the one the traversal was on, whichever of the three things that entry
     *       does failed — the identity check, the clock check or the capture itself — so its capture was
     *       not obtained and it is left out. Failing on the first room reports none; failing on the last
     *       reports every other one;</li>
     *   <li>{@link SiteStepFailurePhase#SITE_SNAPSHOT_ASSEMBLY},
     *       {@link SiteStepFailurePhase#HISTORY_RECORD} and
     *       {@link SiteStepFailurePhase#ARCHIVE_RESERVATION} report every room, because by then the
     *       traversal finished. A candidate the site refuses does not take those captures back, and
     *       neither does a history that would not accept it nor an archive with no room for it;</li>
     *   <li>{@link SiteStepFailurePhase#ARCHIVE_BARRIER} and
     *       {@link SiteStepFailurePhase#DATASET_PRECHECK} report none: both stop the attempt before
     *       any room runs.</li>
     * </ul>
     *
     * <p>It is derived on each call and never cached, so it holds nothing and cannot drift from the
     * components. A diagnosis that names a room {@link SiteStepFailurePhase#ROOM_CAPTURE} never reached
     * is not one a coordinator produces; were one assembled by hand, this reports no captures rather
     * than throwing, because it is read while a failure is being described and must not eclipse a cause.
     *
     * @return an unmodifiable list of the rooms already captured, empty when none was
     */
    List<RoomCode> capturedRooms() {
        return switch (phase) {
            case TARGET_PREPARATION, ROOM_READINESS_CHECK, DATASET_PRECHECK, ROOM_EXECUTION,
                    RETURNED_TICK_CHECK, ROOM_CLOCK_CHECK -> List.of();
            case ROOM_CAPTURE -> capturedBeforeTheNamedRoom();
            case ARCHIVE_BARRIER -> List.of();
            case SITE_SNAPSHOT_ASSEMBLY, HISTORY_RECORD, ARCHIVE_RESERVATION -> completedRooms;
        };
    }

    /** The prefix of the advanced rooms that precedes the room the capture traversal stopped on. */
    private List<RoomCode> capturedBeforeTheNamedRoom() {
        int stoppedAt = room.map(completedRooms::indexOf).orElse(-1);
        return stoppedAt < 0 ? List.of() : List.copyOf(completedRooms.subList(0, stoppedAt));
    }

    /**
     * Returns a one-line description for a person reading a log or a stack trace.
     *
     * <p>It is a <b>rendering</b> of the components, not the contract: code reads the components. Only
     * what is known appears, so an absent value leaves no placeholder behind.
     *
     * @return the description used as the message of the coordination exception
     */
    String describe() {
        StringBuilder text = new StringBuilder("site step failed during ").append(phase);
        room.ifPresent(code -> text.append(" in room '").append(code.value()).append('\''));
        text.append(": last confirmed tick ").append(lastCompletedTick.index());
        targetTick.ifPresent(tick -> text.append(", target tick ").append(tick.index()));
        expectedTick.ifPresent(tick -> text.append(", expected ").append(tick));
        observedTick.ifPresent(tick -> text.append(", found ").append(tick));
        text.append(", completed ").append(codes(completedRooms));
        text.append(", pending ").append(codes(pendingRooms));
        if (phase == SiteStepFailurePhase.ROOM_CAPTURE
                || phase == SiteStepFailurePhase.SITE_SNAPSHOT_ASSEMBLY)
            text.append(", captured ").append(codes(capturedRooms()));
        text.append("; caused by ").append(causeType.getName());
        causeMessage.ifPresent(message -> text.append(": ").append(message));
        return text.toString();
    }

    /** Renders room codes as their declared values. */
    private static String codes(List<RoomCode> rooms) {
        return rooms.stream().map(RoomCode::value).toList().toString();
    }
}

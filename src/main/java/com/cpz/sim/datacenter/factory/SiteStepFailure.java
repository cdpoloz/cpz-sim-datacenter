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
        text.append("; caused by ").append(causeType.getName());
        causeMessage.ifPresent(message -> text.append(": ").append(message));
        return text.toString();
    }

    /** Renders room codes as their declared values. */
    private static String codes(List<RoomCode> rooms) {
        return rooms.stream().map(RoomCode::value).toList().toString();
    }
}

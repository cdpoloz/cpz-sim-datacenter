package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Objects;
import java.util.Optional;

/**
 * What is known about a targeted operation that failed <b>after</b> its execution had begun.
 *
 * <p>Validation and execution are two different phases, and this record belongs to the second one
 * alone. A request that does not pass validation is refused with a {@link SiteOperationRejection},
 * which describes something that never happened; this record exists only once the site has started to
 * change an entity and something unexpected escaped from that change. The two never stand in for each
 * other, and a site keeps them in separate fields.
 *
 * <h2>What a failure of this kind means</h2>
 * <p>That the mutation <b>may be partial</b>, and that nothing here knows whether it is. There is no
 * rollback, no retry and no compensation: the entity is left exactly as the failing call left it,
 * whatever that is, and the site is stopped rather than allowed to advance over a state no one can
 * describe. Only a global restart produces a site that may be advanced again.
 *
 * <p>What the failure does <b>not</b> touch is just as much part of the contract: the last confirmed
 * tick, the snapshot published with it, the history recorded for the current run and the durable
 * archive are left exactly as the last complete advance left them, the same instances included. No
 * advance is invented to carry the failure, and no tick is confirmed, retracted or renumbered.
 *
 * <h2>Read by field</h2>
 * <p>Everything a caller needs is a component, {@link #describe()} is for a person, and absence is
 * reported as an empty {@link Optional} rather than as a placeholder. The room is always known,
 * because execution cannot begin until it has been resolved; at most one entity component is present,
 * because an operation addresses one entity.
 *
 * <h2>What it does not hold</h2>
 * <p>No {@link Throwable}: a stack trace and a suppressed list are mutable, so only the type and the
 * message of the cause are kept. The original exception stays reachable through
 * {@link DatacenterSiteOperationException#getCause()}. It holds no session, model, system, server or
 * live clock either, so keeping one retains nothing of the run that produced it.
 *
 * @param operation the order that was being carried out
 * @param room room it was carried out in, always known
 * @param unitCode cooling-unit code it addressed, absent when it addressed no unit
 * @param rack rack it addressed, absent when it addressed no rack
 * @param server installed-server position it addressed, absent when it addressed none
 * @param lastCompletedTick last global tick confirmed before the operation, which the failure leaves
 *        untouched
 * @param causeType runtime type of the original exception
 * @param causeMessage message of the original exception, absent when it had none or could not
 *        produce one
 *
 * @author CPZ
 */
record SiteOperationFailure(
        SiteOperationKind operation,
        RoomCode room,
        Optional<String> unitCode,
        Optional<RackLocation> rack,
        Optional<ServerLocation> server,
        SimulationTick lastCompletedTick,
        Class<? extends Throwable> causeType,
        Optional<String> causeMessage
) {

    /**
     * Creates the diagnosis of a failed execution.
     *
     * @throws NullPointerException if any component is {@code null}
     */
    SiteOperationFailure {
        Objects.requireNonNull(operation, "operation cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(unitCode, "unitCode cannot be null");
        Objects.requireNonNull(rack, "rack cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
        Objects.requireNonNull(lastCompletedTick, "lastCompletedTick cannot be null");
        Objects.requireNonNull(causeType, "causeType cannot be null");
        Objects.requireNonNull(causeMessage, "causeMessage cannot be null");
    }

    /**
     * Returns a one-line description for a person reading a log or a stack trace.
     *
     * <p>A <b>rendering</b> of the components, not the contract. Only what is known appears.
     *
     * @return the description used as the message of the operation exception
     */
    String describe() {
        StringBuilder text = new StringBuilder("operation ").append(operation)
                .append(" failed after it began, in room '").append(room.value()).append('\'');
        unitCode.ifPresent(code -> text.append("; cooling unit '").append(code).append('\''));
        rack.ifPresent(location -> text.append("; rack '").append(location.code()).append('\''));
        server.ifPresent(location -> text.append("; server '").append(location.code()).append('\''));
        text.append("; last confirmed global tick ").append(lastCompletedTick.index())
                .append("; cause ").append(causeType.getName());
        causeMessage.ifPresent(message -> text.append(": ").append(message));
        return text.toString();
    }
}

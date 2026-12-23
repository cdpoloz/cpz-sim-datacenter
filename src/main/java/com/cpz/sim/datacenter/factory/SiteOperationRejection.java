package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.Objects;
import java.util.Optional;

/**
 * Why one targeted request was refused, as immutable values.
 *
 * <p>A rejection describes a request that <b>never happened</b>. It is produced while the request is
 * still being validated, before anything of the site has been touched, so there is no mutation to
 * describe, nothing to undo and no state to report: the site is exactly as it was and goes on
 * accepting work. That is the whole difference between this record and {@link SiteOperationFailure},
 * which describes an execution that had already begun.
 *
 * <h2>Read by field</h2>
 * <p>Everything a caller needs is a component. {@link #describe()} renders those components for a
 * person reading a log, and it is not the contract: no code should parse it.
 *
 * <h2>Four questions, and absence is an answer</h2>
 * <p>The record answers which operation was asked for, in which room, on which entity and why. The
 * operation is always known — it is what the call itself was — and the other three may be absent,
 * which is reported as an empty {@link Optional} and never as a blank code or a placeholder.
 *
 * <h2>The requested target, never the resolved one</h2>
 * <p>What a rejection reports is what the caller <b>asked for</b>: it is built from a
 * {@link SiteOperationRequest}, and every datum the caller supplied survives into it whatever stage
 * refused — the guards that refuse before looking anything up included. So a room code here is not
 * evidence that the site declares that room, and a unit code or a position is not evidence that the
 * room declares either; they are the arguments of a request that was turned down, nothing more.
 *
 * <p>A datum is absent only when it was {@code null}, when the order takes no target of that kind,
 * or when the request named no entity at all. Nothing is ever derived to fill a gap, and no lookup
 * is made for the sake of a message: in particular {@link #rack()} is <b>always empty</b>, because
 * no order addresses a rack and the location of a dedicated unit belongs to the unit that resolved,
 * not to the code that failed to. A resolved target is reported by {@link SiteOperationFailure}
 * instead, which exists only once execution has begun. At most one entity component is present,
 * because an operation addresses one entity.
 *
 * <h2>Values only</h2>
 * <p>Nothing mutable is reachable from here. The components are a code, an enum, a room code and the
 * two location records, all immutable, and there is deliberately no session, model, system, unit
 * definition, server or snapshot: a refusal explains a request, it does not hand out the thing the
 * request named. That also means a rejection kept by a caller stays true for ever — it describes one
 * request at one moment, and the site may be restarted, advanced or rebuilt without changing it.
 *
 * @param operation the order that was refused, always known
 * @param room room the request named, absent when none was supplied
 * @param unitCode cooling-unit code the request named, absent when the request named no unit
 * @param rack always empty: no order names a rack, and none is derived for a refusal
 * @param server installed-server position the request named, absent when the request named none
 * @param reason why the request was refused
 *
 * @author CPZ
 */
record SiteOperationRejection(
        SiteOperationKind operation,
        Optional<RoomCode> room,
        Optional<String> unitCode,
        Optional<RackLocation> rack,
        Optional<ServerLocation> server,
        SiteOperationReason reason
) {

    /**
     * Creates a rejection.
     *
     * @throws NullPointerException if any component is {@code null}; an unknown value is an empty
     *         {@link Optional}, never a {@code null} one
     */
    SiteOperationRejection {
        Objects.requireNonNull(operation, "operation cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(unitCode, "unitCode cannot be null");
        Objects.requireNonNull(rack, "rack cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
        Objects.requireNonNull(reason, "reason cannot be null");
    }

    /**
     * Returns a one-line description for a person reading a log or a stack trace.
     *
     * <p>It is a <b>rendering</b> of the components, not the contract. Only what is known appears, so
     * an absent value leaves no placeholder behind, and the codes are quoted so that a code which is
     * blank-looking, or surrounded by spaces, can still be told apart from an absent one.
     *
     * @return the description used as the message of the rejected-operation exception
     */
    String describe() {
        StringBuilder text = new StringBuilder("operation ").append(operation)
                .append(" refused: ").append(reason);
        room.ifPresent(code -> text.append("; room '").append(code.value()).append('\''));
        unitCode.ifPresent(code -> text.append("; cooling unit '").append(code).append('\''));
        rack.ifPresent(location -> text.append("; rack '").append(location.code()).append('\''));
        server.ifPresent(location -> text.append("; server '").append(location.code()).append('\''));
        return text.toString();
    }
}

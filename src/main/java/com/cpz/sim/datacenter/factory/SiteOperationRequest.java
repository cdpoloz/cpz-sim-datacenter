package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.Objects;
import java.util.Optional;

/**
 * What a caller <b>asked for</b>, exactly as it was supplied, before anything is resolved.
 *
 * <p>It is the requested target, and it is deliberately not the resolved one. Nothing here has been
 * looked up, so holding a room code is no evidence that the site declares that room, and holding a
 * unit code or a position is no evidence that the room declares either. The two ideas are kept in
 * two different types: a request says what was named, {@link SiteOperationFailure} says what was
 * reached.
 *
 * <h2>Why a request exists at all</h2>
 * <p>So that a refusal cannot lose the arguments it is refusing. Every rejection is built from one
 * of these, through {@link #refused(SiteOperationReason)}, which means the operation and every
 * datum the caller supplied survive <b>whatever stage refuses</b> — including the stages that
 * refuse before looking anything up, where there is no resolved target to report and the request is
 * the only thing there is. A caller holding several orders can then tell their refusals apart.
 *
 * <h2>Absence</h2>
 * <p>A component is absent when the caller supplied {@code null}, when the order does not take that
 * kind of target at all, or when the request was made for a purpose that names no entity. Absence
 * is never filled in later: nothing here derives one datum from another, and in particular no
 * {@link com.cpz.sim.datacenter.model.RackLocation} is ever computed, because no order addresses a
 * rack. At most one entity component is present, because an order addresses one entity.
 *
 * <p>Every component is immutable, so a request exposes nothing of the site and stays true for ever.
 *
 * @param operation the order being asked for, always known
 * @param room room code as supplied, absent when none was
 * @param unitCode cooling-unit code as supplied, absent when none was or the order takes none
 * @param server installed-server position as supplied, absent when none was or the order takes none
 *
 * @author CPZ
 */
record SiteOperationRequest(
        SiteOperationKind operation,
        Optional<RoomCode> room,
        Optional<String> unitCode,
        Optional<ServerLocation> server
) {

    /**
     * Creates a request.
     *
     * @throws NullPointerException if any component is {@code null}; a datum that was not supplied
     *         is an empty {@link Optional}, never a {@code null} one
     */
    SiteOperationRequest {
        Objects.requireNonNull(operation, "operation cannot be null");
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(unitCode, "unitCode cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
    }

    /**
     * A request that names a room and <b>no entity</b>, because the operation addresses none.
     *
     * <p>This is what resolving a room on its own produces: there is no entity to report, so none
     * is reported, and that absence is the honest answer rather than a missing datum.
     *
     * @param operation the order being asked for
     * @param room room code as supplied, or {@code null}
     * @return the request
     */
    static SiteOperationRequest ofRoom(SiteOperationKind operation, RoomCode room) {
        return new SiteOperationRequest(operation, Optional.ofNullable(room), Optional.empty(),
                Optional.empty());
    }

    /**
     * A request that names a room and a cooling unit, of either family.
     *
     * @param operation the order being asked for
     * @param room room code as supplied, or {@code null}
     * @param unitCode unit code as supplied, or {@code null}; it is kept exactly, never trimmed
     * @return the request
     */
    static SiteOperationRequest ofUnit(SiteOperationKind operation, RoomCode room, String unitCode) {
        return new SiteOperationRequest(operation, Optional.ofNullable(room),
                Optional.ofNullable(unitCode), Optional.empty());
    }

    /**
     * A request that names a room and an installed-server position.
     *
     * @param operation the order being asked for
     * @param room room code as supplied, or {@code null}
     * @param server position as supplied, or {@code null}; it is kept whole and structured, so the
     *        column, the rack code and the slot stay separate and nothing is parsed out of a code
     * @return the request
     */
    static SiteOperationRequest ofServer(SiteOperationKind operation, RoomCode room,
            ServerLocation server) {
        return new SiteOperationRequest(operation, Optional.ofNullable(room), Optional.empty(),
                Optional.ofNullable(server));
    }

    /**
     * Turns this request into the refusal of it.
     *
     * <p>The operation and every supplied datum are carried over unchanged, which is the whole
     * point: a refusal describes the request that was refused, so two requests that differ in any
     * argument produce two refusals that differ in that argument. The rack slot of the rejection
     * stays empty, because no order names a rack and nothing is derived to fill it.
     *
     * @param reason why the request is being refused
     * @return the immutable diagnosis
     *
     * @throws NullPointerException if {@code reason} is {@code null}
     */
    SiteOperationRejection refused(SiteOperationReason reason) {
        return new SiteOperationRejection(operation, room, unitCode, Optional.empty(), server, reason);
    }

    /**
     * Throws the refusal of this request.
     *
     * @param reason why the request is being refused
     * @return never; declared so a caller may write {@code throw request.reject(reason)} and make
     *         the control flow obvious to a reader and to the compiler
     */
    SiteOperationRejectedException reject(SiteOperationReason reason) {
        return new SiteOperationRejectedException(refused(reason));
    }
}

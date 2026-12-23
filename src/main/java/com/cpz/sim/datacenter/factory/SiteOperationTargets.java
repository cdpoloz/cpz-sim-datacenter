package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.cooling.CoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.RackCoolingUnitDefinition;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.system.CoolingSystem;
import com.cpz.sim.datacenter.system.RackCoolingSystem;

import java.util.Map;
import java.util.Optional;

/**
 * Resolves the destination of a targeted operation, and refuses the request when it has none.
 *
 * <p>One room, one entity, one call. Everything here is a <b>pure lookup</b>: it reads the map it is
 * given and the definitions that map reaches, and it advances nothing, reads no input sample,
 * consumes no random generator, takes no capture, records no history and publishes nothing. Resolving
 * a destination therefore costs a site nothing, and resolving one that does not exist costs it
 * nothing either.
 *
 * <h2>No registry of its own</h2>
 * <p>This class is static and holds no state, deliberately. The owned sessions are the single source
 * of truth about which rooms exist, and they are passed in at every call rather than indexed once:
 * an index built beside them would be a second registry, and a successful restart replaces the
 * sessions as a whole, which would leave that index describing rooms that no longer exist and
 * handing out sessions that nothing advances any more. Nothing cached here can survive a rebuild,
 * because nothing is cached here.
 *
 * <h2>How a room is identified</h2>
 * <p>By its {@link RoomCode}, exactly, and by nothing else. The code must be supplied even when the
 * site owns a single room: there is no default room, no active room, no search across rooms and no
 * selection by name, ordinal or position. Equality is the equality of the record, which is the
 * equality of its string: {@code "room-01"}, {@code "ROOM-01 "} and {@code "ROOM-01"} are three
 * different codes, and none of them is normalised into another. A code the site does not declare is
 * refused, and so is an absent one.
 *
 * @author CPZ
 */
final class SiteOperationTargets {

    private SiteOperationTargets() {
    }

    /**
     * Resolves the room an operation addresses, among the sessions a site owns.
     *
     * <p>The session that comes back is the live one, the very object the site advances, and it is
     * returned to the owner of those sessions alone: this class is package-private, it is called from
     * the coordinator that owns the map, and nothing it returns reaches a caller outside the package.
     * A refusal, by contrast, carries values only, so the reason a request failed never exposes the
     * thing the request was looking for.
     *
     * <p>A refusal here carries the <b>whole request</b>, the entity included. That the room did
     * not resolve says nothing about the entity, which was never looked at, and dropping it would
     * make two orders naming different units in the same unknown room produce the same refusal.
     *
     * @param request what the caller asked for, carried into any refusal unchanged
     * @param rooms the owned sessions, keyed by room code, in declaration order
     * @return the session of that room, never {@code null}
     *
     * @throws SiteOperationRejectedException if the request supplied no room code, or if the site
     *         declares no room with exactly that code; nothing is touched either way
     */
    static RoomSimulationSession room(
            SiteOperationRequest request,
            Map<RoomCode, RoomSimulationSession> rooms
    ) {
        RoomCode room = request.room().orElse(null);
        if (room == null) throw request.reject(SiteOperationReason.MISSING_ARGUMENT);
        RoomSimulationSession session = rooms.get(room);
        if (session == null) throw request.reject(SiteOperationReason.UNKNOWN_ROOM);
        return session;
    }

    /**
     * Resolves the room-cooling controller that holds a SUPPLY or EXHAUST unit of a resolved room.
     *
     * <p>The controller is the <b>effective</b> one: the very {@link CoolingSystem} the room's
     * composition registered and the thermal route of that room consumes, on the coupled route and
     * on the conventional one alike. There is no second controller and no copy of the states, so an
     * order and the simulation can never disagree about which unit is in service.
     *
     * <h2>Local codes, two families</h2>
     * <p>A unit code is <b>local to its room</b>: the same code may name different units in two
     * rooms, and a code one room declares means nothing in another. Membership is therefore asked of
     * this room's own configuration and matched exactly, the way a room code is.
     *
     * <p>A code this room does not declare as a room unit is looked for once more, among its
     * dedicated rack units, so that pointing a room order at rack equipment is reported as the other
     * family rather than as a code that does not exist. That second look is a <b>diagnosis only</b>:
     * it never makes a room order act on a rack unit, and both families keep their own controller.
     *
     * <p>What comes back is the controller, not a unit: the definition is the proof the unit exists
     * and nothing else is taken from it. It is returned to the coordinator that owns the session,
     * stays inside this package, and no operation hands it, its states or its reset to a caller.
     *
     * @param request what the caller asked for, carried into any refusal unchanged
     * @param session the owned session of the room this order already resolved
     * @return the room-cooling controller of that room
     *
     * @throws SiteOperationRejectedException if the request supplied no unit code, if the room
     *         declares no unit with that code, or if the code names a unit of the other family;
     *         nothing is touched in any of the three cases
     */
    static CoolingSystem roomCoolingUnit(SiteOperationRequest request, RoomSimulationSession session) {
        String unitCode = request.unitCode().orElse(null);
        if (unitCode == null) throw request.reject(SiteOperationReason.MISSING_ARGUMENT);
        CoolingSystem cooling = session.composition().coolingSystem();
        for (CoolingUnitDefinition unit : cooling.configuration().units())
            if (unit.code().equals(unitCode)) return cooling;
        throw request.reject(declaresRackUnit(session, unitCode)
                ? SiteOperationReason.WRONG_UNIT_FAMILY
                : SiteOperationReason.UNKNOWN_UNIT);
    }

    /**
     * Whether a room declares a dedicated rack unit with that code, which only diagnoses a refusal.
     *
     * <p>A room without dedicated rack cooling declares none, so the answer is simply {@code false}
     * and the refusal stays {@link SiteOperationReason#UNKNOWN_UNIT}.
     */
    private static boolean declaresRackUnit(RoomSimulationSession session, String unitCode) {
        Optional<RackCoolingSystem> rack = session.composition().rackCoolingSystem();
        if (rack.isEmpty()) return false;
        for (RackCoolingUnitDefinition unit : rack.orElseThrow().configuration().units())
            if (unit.code().equals(unitCode)) return true;
        return false;
    }

    /**
     * Resolves a dedicated rack cooling unit of a resolved room, with the rack it serves.
     *
     * <p>The controller is the <b>effective</b> one: the {@link RackCoolingSystem} the coupled room
     * system holds and reads on every tick, through
     * {@link RackCoolingSystem#currentUnitSnapshots()}, to decide which units draw their electrical
     * power and which contribute their airflow and cooling capacity. There is no copy of the states
     * anywhere, so an order reaches the very instance the thermal model consumes.
     *
     * <h2>Two families, kept apart</h2>
     * <p>Room cooling and dedicated rack cooling have two controllers, and this resolves only the
     * second. A code the room declares as a <em>room</em> unit is refused as
     * {@link SiteOperationReason#WRONG_UNIT_FAMILY}, not as an unknown one; the configuration
     * validator already forbids one code naming both a room unit and a rack unit of the same room,
     * so a code belongs to at most one family and the two can never be confused.
     *
     * <p>A room that declares no dedicated cooling, which includes every room on the conventional
     * thermal route, reports {@link SiteOperationReason#NO_RACK_COOLING} rather than an unknown
     * code: it is not a mistyped unit, it is an installation without that equipment.
     *
     * <h2>The rack is the complete location</h2>
     * <p>The unit that comes back carries its {@link com.cpz.sim.datacenter.model.RackLocation},
     * which is <b>column and rack code together</b>. Two columns may declare the same rack code, so
     * the code alone identifies nothing; the complete location is what ties a unit to one rack, and
     * it is what the association is read from and what a diagnosis reports. The configuration
     * validator already guarantees that location exists in the room and that no two dedicated units
     * share it, so the association resolved here is one to one.
     *
     * <p>The {@link com.cpz.sim.datacenter.model.RackLocation} that comes back belongs to the
     * <b>resolved</b> unit, so it exists only once one has been found. A refusal never carries one:
     * no order names a rack, and deriving one from a code that resolved to nothing would report a
     * target the caller never asked for.
     *
     * @param request what the caller asked for, carried into any refusal unchanged
     * @param session the owned session of the room this order already resolved
     * @return the controller and the definition of the addressed unit
     *
     * @throws SiteOperationRejectedException if the request supplied no unit code, if the room has
     *         no dedicated rack cooling, if it declares no dedicated unit with that code, or if the
     *         code names a unit of the other family; nothing is touched in any of those cases
     */
    static RackUnit rackCoolingUnit(SiteOperationRequest request, RoomSimulationSession session) {
        String unitCode = request.unitCode().orElse(null);
        if (unitCode == null) throw request.reject(SiteOperationReason.MISSING_ARGUMENT);
        Optional<RackCoolingSystem> dedicated = session.composition().rackCoolingSystem();
        if (dedicated.isEmpty()) throw request.reject(SiteOperationReason.NO_RACK_COOLING);
        RackCoolingSystem system = dedicated.orElseThrow();
        for (RackCoolingUnitDefinition unit : system.configuration().units())
            if (unit.code().equals(unitCode)) return new RackUnit(system, unit);
        throw request.reject(declaresRoomUnit(session, unitCode)
                ? SiteOperationReason.WRONG_UNIT_FAMILY
                : SiteOperationReason.UNKNOWN_UNIT);
    }

    /** Whether a room declares a SUPPLY or EXHAUST unit with that code; only diagnoses a refusal. */
    private static boolean declaresRoomUnit(RoomSimulationSession session, String unitCode) {
        for (CoolingUnitDefinition unit : session.composition().coolingSystem().configuration().units())
            if (unit.code().equals(unitCode)) return true;
        return false;
    }

    /**
     * Resolves the server installed at one position of a resolved room.
     *
     * <p>The position is a {@link ServerLocation}: <b>column, rack code and slot together</b>, each
     * one an opaque code, and it is matched exactly. It is local to the room, which is why the room
     * is resolved first: two rooms may install servers at the very same position, and those are two
     * different machines with possibly different models. Nothing is derived from the rendered text
     * of a location, so two positions whose {@link ServerLocation#code()} happens to read the same
     * stay distinct here as well.
     *
     * <h2>Three ways not to find a server</h2>
     * <p>They are told apart, because they ask for different corrections:
     * <ul>
     *   <li>the room has no such rack — an unknown column or an unknown rack code;</li>
     *   <li>the rack has no such slot. Slots are opaque codes a rack declares, not positions that
     *       can be counted or guessed, so one that was never declared names nothing;</li>
     *   <li>the rack declares the slot and it is <b>empty</b>, which is
     *       {@link SiteOperationReason#EMPTY_SLOT} rather than an unknown position.</li>
     * </ul>
     *
     * <p>What comes back is the live server of that room's model, which is what an availability
     * order acts on. It is returned to the coordinator that owns the session and never leaves this
     * package; a refusal, in contrast, carries only the position as a value.
     *
     * <p>A refusal carries the position <b>whole and structured</b>, exactly as it was supplied:
     * column, rack code and slot stay separate, so a caller reads back what it asked for instead of
     * a rendered code it would have to parse.
     *
     * @param request what the caller asked for, carried into any refusal unchanged
     * @param session the owned session of the room this order already resolved
     * @return the server installed at that position
     *
     * @throws SiteOperationRejectedException if the request supplied no position, if the room has
     *         no such position, or if the position is a declared but empty slot; nothing is touched
     */
    static Server installedServer(SiteOperationRequest request, RoomSimulationSession session) {
        ServerLocation location = request.server().orElse(null);
        if (location == null) throw request.reject(SiteOperationReason.MISSING_ARGUMENT);
        Datacenter datacenter = session.datacenter();
        // The rack and the slot are checked first, and in this order, because
        // Datacenter.getServer throws for a rack or a slot the room does not declare and answers
        // with an empty optional only for a slot that exists and is empty. Asking it first would
        // turn two of the three refusals into an exception escaping the validation phase, which is
        // exactly what this phase exists to prevent.
        Optional<Rack> rack = datacenter.findRack(location.rackLocation());
        if (rack.isEmpty() || !rack.orElseThrow().hasSlot(location.slot()))
            throw request.reject(SiteOperationReason.UNKNOWN_SERVER);
        return datacenter.getServer(location)
                .orElseThrow(() -> request.reject(SiteOperationReason.EMPTY_SLOT));
    }

    /**
     * A resolved dedicated unit: the controller that owns its state and the definition that names
     * the rack it serves.
     *
     * <p>Both halves are needed and neither is enough on its own. The controller is where an order
     * lands; the definition is where the complete {@link com.cpz.sim.datacenter.model.RackLocation}
     * comes from, which is what a diagnosis reports and what distinguishes two units whose racks
     * share a code in different columns.
     *
     * <p>It never leaves this package: the coordinator that owns the session is the only caller,
     * and no operation hands a controller, a state or a reset to anyone outside.
     *
     * @param system the dedicated controller of that room
     * @param definition the immutable definition of the addressed unit
     */
    record RackUnit(RackCoolingSystem system, RackCoolingUnitDefinition definition) {
    }
}

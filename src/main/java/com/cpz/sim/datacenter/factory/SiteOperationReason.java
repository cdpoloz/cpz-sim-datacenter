package com.cpz.sim.datacenter.factory;

/**
 * Why a targeted operation was refused, as a value code rather than a sentence.
 *
 * <p>A refusal is meant to be acted upon by code, so the reason is read as a constant and never parsed
 * out of a message. Each constant answers one question — what was wrong with the request — and says
 * nothing about what the site did next, because a refused request changes nothing at all.
 *
 * <p>The vocabulary grows with the operations that can produce it: a constant exists only once some
 * call can really be refused for that reason, so there is no code here that nothing ever reports.
 *
 * @author CPZ
 */
enum SiteOperationReason {

    /**
     * A datum the request needs was not supplied.
     *
     * <p>This is the reason a null room code, unit code or location produces. The request is refused
     * the same way any other invalid one is, with the operation still named, rather than failing with
     * an exception that says nothing about what was being asked for.
     */
    MISSING_ARGUMENT,

    /**
     * The site declares no room with that exact code.
     *
     * <p>Equality is the equality of {@link com.cpz.sim.datacenter.model.RoomCode}, which is exact: a
     * difference of case or surrounding space is a different code, not the same one spelt differently,
     * and nothing is trimmed, normalised or matched by name, ordinal or similarity. A site with a
     * single room refuses a code that is not that room's: there is no default, active or implicit room.
     */
    UNKNOWN_ROOM,

    /**
     * The room declares no cooling unit with that exact code.
     *
     * <p>Unit codes are local to a room: two rooms may declare the same code for two different
     * units, and a code one room declares means nothing in another. Matching is exact, like a room
     * code, so nothing is trimmed or folded. A code that belongs to the <em>other</em> cooling
     * family of the same room is reported as {@link #WRONG_UNIT_FAMILY} instead, because that is a
     * different mistake.
     */
    UNKNOWN_UNIT,

    /**
     * The room declares that code, but for a unit of the other cooling family.
     *
     * <p>Room cooling — SUPPLY and EXHAUST — and dedicated rack cooling are two families with two
     * controllers, and an order addresses one of them. Naming a rack unit in a room-cooling order,
     * or a room unit in a rack-cooling order, is refused with this reason rather than with
     * {@link #UNKNOWN_UNIT}: the equipment exists, but not where the order was pointed.
     */
    WRONG_UNIT_FAMILY,

    /**
     * The room has no dedicated rack cooling at all.
     *
     * <p>Dedicated rack cooling is optional, and a room that declares none has no unit of that
     * family to address — not an unknown one, simply none. It is reported apart from
     * {@link #UNKNOWN_UNIT} because the two call for different corrections: one is a wrong code,
     * the other an installation that does not have the equipment.
     *
     * <p>It is also what a room on the conventional thermal route reports, because the dedicated
     * controller only exists with the coupled room-air model.
     */
    NO_RACK_COOLING,

    /**
     * The room installs no server at that position, and the position itself is not one of its slots.
     *
     * <p>It covers a column the room does not have, a rack code that column does not declare, and a
     * slot that rack does not declare. Slots are <b>opaque codes</b> declared by their rack: they
     * are not numbers, not ordered and not derivable, so a slot the rack never declared names
     * nothing at all. A slot the rack <em>does</em> declare but has nobody in is a different
     * answer, {@link #EMPTY_SLOT}.
     *
     * <p>Positions are local to a room. Two rooms may install servers at exactly the same column,
     * rack and slot, and those are two different servers; a position one room has means nothing in
     * another.
     */
    UNKNOWN_SERVER,

    /**
     * The rack declares that slot, but no server is installed in it.
     *
     * <p>Told apart from {@link #UNKNOWN_SERVER} because the two mean different things to whoever
     * gave the order: the position exists and is simply empty, rather than not existing. Nothing is
     * installed, powered on or reserved by this refusal.
     */
    EMPTY_SLOT,

    /**
     * The server is in thermal shutdown, so it cannot be switched on directly.
     *
     * <p>Protection owns that server's availability until its own conditions are met, and a direct
     * power-on would be a way round them. The way back is to ask for a thermal restart, which
     * respects temperature, minimum time and policy, or to take the server over with an explicit
     * power-off, which hands availability back to the operator.
     *
     * <p>It is decided by the protection state, never by the status alone: a server that is
     * {@code OFFLINE} because an operator switched it off is not in this situation and is switched
     * back on without question.
     */
    THERMAL_SHUTDOWN_BLOCKS_POWER_ON,

    /**
     * A thermal restart was asked for a server that is not thermally shut down.
     *
     * <p>There is nothing to recover from: the request would queue a recovery that no protection
     * state is waiting to grant. A server that an operator switched off is in exactly this
     * situation, and so is every server of a room whose input mode installs no protection
     * controller at all.
     */
    NOT_THERMALLY_SHUT_DOWN,

    /**
     * The site cannot accept any targeted operation in its current condition.
     *
     * <p>It is the reason of the common guards: a failed site, a closed one, one that is in the
     * middle of an advance, of a rebuild or of another order, and one whose replay plan has
     * finished — an order becomes visible in the next confirmed tick, and a finished run has none.
     * It is about the site, not about the request, so it is reported before the room is even looked
     * up and it tells a caller nothing about whether the entity it named exists.
     */
    SITE_NOT_OPERABLE
}

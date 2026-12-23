package com.cpz.sim.datacenter.factory;

/**
 * The operations a caller may direct at one entity of one room, between two ticks of a site.
 *
 * <p>This enumeration <b>is</b> the scope of targeted intervention: the three families of D1 - room
 * cooling, dedicated rack cooling and server availability - and nothing else. Mass orders, equipment
 * reset, topology, physical parameters, inputs, load, power, temperature, datasets, replay, the user
 * interface and publication are outside it, and no constant stands for any of them.
 *
 * <h2>Two orders, never one toggle</h2>
 * <p>Activation and deactivation are <b>separate</b> constants, not one constant plus a direction, and
 * there is no constant that inverts a state. An order says what the state must become, so repeating it
 * asks for the same thing again and a caller never has to read a state to know what its own order will
 * do. The pre-existing {@code toggle} of the cooling systems is untouched and stays out of this path.
 *
 * <h2>What a constant is for</h2>
 * <p>It names the <em>intent</em> of a call, so that a refusal can say which order was refused even
 * when nothing else about the call could be resolved. It carries no behaviour, resolves nothing and
 * selects no entity: the room and the entity travel beside it as their own values.
 *
 * @author CPZ
 */
enum SiteOperationKind {

    /** Put a SUPPLY or EXHAUST unit of a room into service. */
    ROOM_COOLING_ENABLE,

    /** Take a SUPPLY or EXHAUST unit of a room out of service. */
    ROOM_COOLING_DISABLE,

    /** Put a dedicated rack cooling unit into service. */
    RACK_COOLING_ENABLE,

    /** Take a dedicated rack cooling unit out of service. */
    RACK_COOLING_DISABLE,

    /** Switch an installed server off by operator command. */
    SERVER_POWER_OFF,

    /** Switch an installed server on again after an operator command switched it off. */
    SERVER_POWER_ON,

    /** Ask a thermally shut-down server to come back once its own conditions allow it. */
    SERVER_THERMAL_RESTART_REQUEST
}

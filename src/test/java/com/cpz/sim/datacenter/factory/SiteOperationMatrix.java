package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * Every targeted operation as one list, so a rule can be asserted of <b>all</b> of them.
 *
 * <p>Several guarantees of MS07 are about every order rather than about any one of them: the common
 * guards, what a refusal carries, what reentrancy does. Writing them once per order would make it
 * easy for a later order to escape the rule quietly, so the orders are listed here and the rules
 * iterate over the list.
 *
 * <p>The list covers both cooling families in <b>both requested states</b> and all three server
 * orders, because an order's identity includes which state it asks for: enabling and disabling are
 * two orders, and a refusal must name the one that was given.
 *
 * <p>Each entry knows the target it supplies, so a test can check that a refusal echoes <b>that</b>
 * target and not another. {@link #invokeWithoutEntity} gives the same order with its entity left
 * out, which is how "a room with no entity" is covered next to "an entity with no room".
 *
 * @author CPZ
 */
record SiteOperationMatrix(
        String name,
        SiteOperationKind kind,
        Optional<String> unitCode,
        Optional<ServerLocation> server,
        boolean acceptedWhenHealthy,
        BiConsumer<DatacenterSiteCoordinator, RoomCode> invoke,
        BiConsumer<DatacenterSiteCoordinator, RoomCode> invokeWithoutEntity
) {

    /** A SUPPLY unit both rooms of the example site declare. */
    static final String ROOM_UNIT = "SUPPLY-C01-C02";
    /** A dedicated unit ROOM-01 of the example site declares. */
    static final String RACK_UNIT = "RACK-COOLING-C01-R01";
    /** A position both rooms of the example site install. */
    static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");

    private static SiteOperationMatrix unitOrder(String name, SiteOperationKind kind, String code,
            boolean rack, boolean enabled) {
        return new SiteOperationMatrix(name, kind, Optional.of(code), Optional.empty(), true,
                (site, room) -> {
                    if (rack) site.setRackCoolingUnitEnabled(room, code, enabled);
                    else site.setRoomCoolingUnitEnabled(room, code, enabled);
                },
                (site, room) -> {
                    if (rack) site.setRackCoolingUnitEnabled(room, null, enabled);
                    else site.setRoomCoolingUnitEnabled(room, null, enabled);
                });
    }

    private static SiteOperationMatrix serverOrder(String name, SiteOperationKind kind,
            ServerLocation server, boolean acceptedWhenHealthy,
            BiConsumer<DatacenterSiteCoordinator, RoomCode> invoke,
            BiConsumer<DatacenterSiteCoordinator, RoomCode> withoutEntity) {
        return new SiteOperationMatrix(name, kind, Optional.empty(), Optional.of(server),
                acceptedWhenHealthy, invoke, withoutEntity);
    }

    /**
     * Every targeted order, with arguments that are valid in {@code ROOM-01} of the example site.
     *
     * <p>{@link #acceptedWhenHealthy} says whether the order also <em>succeeds</em> on a site that
     * is simply at rest. Asking a healthy server for a thermal restart is correctly refused, so that
     * one is listed for the guard rules and excluded from the rules about orders being accepted.
     */
    static List<SiteOperationMatrix> all() {
        return all(ROOM_UNIT, RACK_UNIT, SERVER);
    }

    /**
     * The same seven orders against entities of another room.
     *
     * <p>The guards of MS07 and the end-of-plan guard of MS09 are rules about <b>every</b> order,
     * and a run driven by a plan is a smaller site than the example one. Taking the codes as
     * arguments lets one list of orders serve both, so a later order cannot escape a rule by being
     * exercised on only one of them.
     *
     * @param roomUnitCode a room cooling unit the target room declares
     * @param rackUnitCode a dedicated rack cooling unit the target room declares
     * @param server a position the target room installs
     * @return the seven invocations of the five orders
     */
    static List<SiteOperationMatrix> all(String roomUnitCode, String rackUnitCode,
            ServerLocation server) {
        return allOf(roomUnitCode, rackUnitCode, server);
    }

    private static List<SiteOperationMatrix> allOf(String ROOM_UNIT, String RACK_UNIT,
            ServerLocation SERVER) {
        return List.of(
                unitOrder("room cooling, enable", SiteOperationKind.ROOM_COOLING_ENABLE,
                        ROOM_UNIT, false, true),
                unitOrder("room cooling, disable", SiteOperationKind.ROOM_COOLING_DISABLE,
                        ROOM_UNIT, false, false),
                unitOrder("rack cooling, enable", SiteOperationKind.RACK_COOLING_ENABLE,
                        RACK_UNIT, true, true),
                unitOrder("rack cooling, disable", SiteOperationKind.RACK_COOLING_DISABLE,
                        RACK_UNIT, true, false),
                serverOrder("server power off", SiteOperationKind.SERVER_POWER_OFF, SERVER, true,
                        (site, room) -> site.powerOffServer(room, SERVER),
                        (site, room) -> site.powerOffServer(room, null)),
                serverOrder("server power on", SiteOperationKind.SERVER_POWER_ON, SERVER, true,
                        (site, room) -> site.powerOnServer(room, SERVER),
                        (site, room) -> site.powerOnServer(room, null)),
                serverOrder("server thermal restart request",
                        SiteOperationKind.SERVER_THERMAL_RESTART_REQUEST, SERVER, false,
                        (site, room) -> site.requestServerThermalRestart(room, SERVER),
                        (site, room) -> site.requestServerThermalRestart(room, null)));
    }

    /** The orders that a site at rest carries out rather than refusing. */
    static List<SiteOperationMatrix> accepted() {
        return all().stream().filter(SiteOperationMatrix::acceptedWhenHealthy).toList();
    }

    /** The orders a site at rest carries out, against entities of another room. */
    static List<SiteOperationMatrix> accepted(String roomUnitCode, String rackUnitCode,
            ServerLocation server) {
        return all(roomUnitCode, rackUnitCode, server).stream()
                .filter(SiteOperationMatrix::acceptedWhenHealthy).toList();
    }

    void run(DatacenterSiteCoordinator site, RoomCode room) {
        invoke.accept(site, room);
    }

    void runWithoutEntity(DatacenterSiteCoordinator site, RoomCode room) {
        invokeWithoutEntity.accept(site, room);
    }

    /** Asserts that a refusal of this order echoes the order and the target it supplied. */
    void assertEchoes(SiteOperationRejection rejection, RoomCode room) {
        org.junit.jupiter.api.Assertions.assertEquals(kind, rejection.operation(), name);
        org.junit.jupiter.api.Assertions.assertEquals(Optional.ofNullable(room), rejection.room(), name);
        org.junit.jupiter.api.Assertions.assertEquals(unitCode, rejection.unitCode(), name);
        org.junit.jupiter.api.Assertions.assertEquals(server, rejection.server(), name);
        org.junit.jupiter.api.Assertions.assertTrue(rejection.rack().isEmpty(), name);
    }
}

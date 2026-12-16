package com.cpz.sim.datacenter.model;

import java.util.Objects;

/**
 * Datacenter-wide installed-server identity.
 *
 * <p>{@code room + server} identifies an installed server position across every
 * room. The local {@link ServerLocation} keeps its own meaning unchanged: it
 * identifies the position within its room through {@code column + rackCode +
 * slot}, where the slot is an opaque code declared by the rack.
 *
 * <p>Two rooms that declare the same column, rack code and slot produce equal
 * {@link ServerLocation} values and distinct {@code RoomServerLocation} values,
 * so both coexist as independent keys. Identity is the structural equality of
 * the two components; no textual code is derived, concatenated or parsed, so two
 * positions whose {@link ServerLocation#code()} renders the same text stay
 * distinct here as well.
 *
 * @param room room that contains the installed server
 * @param server installed-server identity local to that room
 *
 * @author CPZ
 */
public record RoomServerLocation(
        RoomCode room,
        ServerLocation server
) {

    /**
     * Creates a datacenter-wide installed-server identity.
     *
     * @throws NullPointerException if {@code room} or {@code server} is {@code null}
     */
    public RoomServerLocation {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(server, "server cannot be null");
    }

    /**
     * Returns the datacenter-wide identity of the rack holding this server.
     *
     * <p>The room is preserved and the local part is delegated to
     * {@link ServerLocation#rackLocation()}, so the rack of a server can be
     * resolved without losing its room.
     *
     * @return the rack identity in the same room as this server
     */
    public RoomRackLocation rackLocation() {
        return new RoomRackLocation(room, server.rackLocation());
    }
}

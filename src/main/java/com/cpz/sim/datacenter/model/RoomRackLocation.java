package com.cpz.sim.datacenter.model;

import java.util.Objects;

/**
 * Datacenter-wide rack identity.
 *
 * <p>{@code room + rack} identifies a rack across every room. The local
 * {@link RackLocation} keeps its own meaning unchanged: it identifies the rack
 * within its room through {@code column + rackCode}, and {@code row} remains
 * rack metadata stored by {@link Rack}, outside this identity.
 *
 * <p>Two rooms that declare the same column and rack code produce equal
 * {@link RackLocation} values and distinct {@code RoomRackLocation} values, so
 * both coexist as independent keys. Identity is the structural equality of the
 * two components; no textual code is derived, concatenated or parsed, which
 * keeps columns and rack codes free to contain hyphens.
 *
 * @param room room that contains the rack
 * @param rack rack identity local to that room
 *
 * @author CPZ
 */
public record RoomRackLocation(
        RoomCode room,
        RackLocation rack
) {

    /**
     * Creates a datacenter-wide rack identity.
     *
     * @throws NullPointerException if {@code room} or {@code rack} is {@code null}
     */
    public RoomRackLocation {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(rack, "rack cannot be null");
    }
}

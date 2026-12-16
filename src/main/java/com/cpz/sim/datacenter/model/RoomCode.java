package com.cpz.sim.datacenter.model;

import java.util.Objects;

/**
 * Identity of a room inside a datacenter.
 *
 * <p>A room is the scope that makes local physical identity unambiguous. Two
 * rooms may declare exactly the same columns, rack codes and slots, so a
 * {@link RackLocation} or a {@link ServerLocation} identifies a position only
 * within one room. {@link RoomRackLocation} and {@link RoomServerLocation}
 * combine this code with those local identities to obtain a datacenter-wide one.
 *
 * <p>The code is an opaque identifier. It is stored exactly as supplied: no
 * trimming, no case normalization, and no required prefix or numeric format.
 * Equality is therefore case sensitive, and this record neither generates codes
 * nor resolves them against any registry.
 *
 * @param value non-blank room code
 *
 * @author CPZ
 */
public record RoomCode(String value) {

    /**
     * Creates a room code.
     *
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is blank
     */
    public RoomCode {
        Objects.requireNonNull(value, "value cannot be null");
        if (value.isBlank()) throw new IllegalArgumentException("value cannot be blank");
    }
}

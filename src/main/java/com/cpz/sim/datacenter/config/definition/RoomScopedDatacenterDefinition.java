package com.cpz.sim.datacenter.config.definition;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Objects;

/**
 * One room of a site, declared by a complete datacenter definition.
 *
 * <p>The room identity is not a separate component: it is derived from
 * {@code definition.layout().room().code()}, so a site declares it exactly once
 * and the configuration can never disagree with itself. {@link #roomCode()}
 * rebuilds it on demand from that single source.
 *
 * <p>The identity is the declared code and nothing else. Neither the room name,
 * nor the position of this room inside its site, nor the file it was read from
 * takes part in it. The code is kept exactly as declared, including case and
 * significant whitespace, as {@link RoomCode} specifies.
 *
 * <p>Construction only checks that the identity can be resolved: a definition,
 * its layout, its room metadata and a valid code. The physical configuration is
 * not validated and no simulation model is built, which remains the work of
 * {@code DatacenterConfigValidator} and the factories. The received definition
 * is kept as supplied, without copying or rewriting.
 *
 * @param definition complete definition of this room, carrying its own identity
 *
 * @author CPZ
 */
public record RoomScopedDatacenterDefinition(DatacenterDefinition definition) {

    /**
     * Creates a room-scoped definition.
     *
     * @throws NullPointerException if {@code definition}, its layout or its room
     *         metadata is {@code null}, or if the declared room code is {@code null}
     * @throws IllegalArgumentException if the declared room code is blank
     */
    public RoomScopedDatacenterDefinition {
        Objects.requireNonNull(definition, "definition cannot be null");
        Objects.requireNonNull(definition.layout(), "definition.layout cannot be null");
        Objects.requireNonNull(definition.layout().room(), "definition.layout.room cannot be null");
        Objects.requireNonNull(definition.layout().room().code(), "definition.layout.room.code cannot be null");
        if (definition.layout().room().code().isBlank())
            throw new IllegalArgumentException("definition.layout.room.code cannot be blank");
    }

    /**
     * Returns the identity of this room, derived from its declared metadata.
     *
     * @return the room code declared by {@code definition.layout().room().code()}
     */
    public RoomCode roomCode() {
        return new RoomCode(definition.layout().room().code());
    }
}

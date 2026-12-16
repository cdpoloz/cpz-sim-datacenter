package com.cpz.sim.datacenter.config.definition;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A site: one or more rooms simulated together.
 *
 * <p>Every room carries its own complete definition and its own identity. Room
 * codes are unique inside a site, compared by {@link RoomCode} equality, which
 * is case sensitive. Beyond that, rooms are independent: two of them may repeat
 * the same columns, rack codes, slots, hot aisles and cooling unit codes,
 * because those identifiers are local to a room. There is no upper bound on the
 * number of rooms.
 *
 * <p>Declaration order is preserved and is the order in which a coordinator will
 * visit the rooms. It carries no identity: a room is found by its code, never by
 * its position.
 *
 * <p>The room list is defensively copied and exposed unmodifiable, so later
 * changes to the list passed to the constructor do not reach this site. That
 * protection covers the outer list only. Each {@link DatacenterDefinition} keeps
 * its own collections, which do not guarantee deep immutability; this record
 * does not copy or rewrite them, so their contract stays unchanged.
 *
 * <p>Building a site resolves and checks identities. It does not validate the
 * physical configuration of any room and builds no simulation model.
 *
 * @param name non-blank site name
 * @param rooms rooms of this site, in declaration order, with unique codes
 *
 * @author CPZ
 */
public record DatacenterSiteDefinition(
        String name,
        List<RoomScopedDatacenterDefinition> rooms
) {

    /** Room code given to a traditional definition that declares none. */
    private static final String FALLBACK_ROOM_CODE = "ROOM-01";

    /**
     * Creates a site definition.
     *
     * @throws NullPointerException if {@code name} or {@code rooms} is {@code null},
     *         or if {@code rooms} contains a {@code null} element
     * @throws IllegalArgumentException if {@code name} is blank, if {@code rooms}
     *         is empty, or if two rooms declare the same code
     */
    public DatacenterSiteDefinition {
        Objects.requireNonNull(name, "name cannot be null");
        if (name.isBlank()) throw new IllegalArgumentException("name cannot be blank");
        Objects.requireNonNull(rooms, "rooms cannot be null");
        List<RoomScopedDatacenterDefinition> copy = new ArrayList<>(rooms);
        if (copy.isEmpty()) throw new IllegalArgumentException("rooms cannot be empty");
        Set<RoomCode> declaredCodes = new HashSet<>();
        for (int i = 0; i < copy.size(); i++) {
            RoomScopedDatacenterDefinition room = copy.get(i);
            Objects.requireNonNull(room, "rooms[" + i + "] cannot be null");
            RoomCode code = room.roomCode();
            if (!declaredCodes.add(code))
                throw new IllegalArgumentException("rooms[" + i + "] repeats room code: " + code.value());
        }
        rooms = Collections.unmodifiableList(copy);
    }

    /**
     * Returns how many rooms this site declares.
     *
     * @return the room count, always at least one
     */
    public int roomCount() {
        return rooms.size();
    }

    /**
     * Finds a room by its declared code.
     *
     * @param code room code to look up
     * @return the room declaring {@code code}, or empty when no room does
     *
     * @throws NullPointerException if {@code code} is {@code null}
     */
    public Optional<RoomScopedDatacenterDefinition> findRoom(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        for (RoomScopedDatacenterDefinition room : rooms)
            if (room.roomCode().equals(code)) return Optional.of(room);
        return Optional.empty();
    }

    /**
     * Adapts a traditional single-room definition into a site of one room.
     *
     * <p>The definition name becomes the site name. When the layout already
     * declares a valid room code, the definition is kept as received. Only when
     * the room metadata is absent, or its code is {@code null}, is the fallback
     * code {@code ROOM-01} applied, by building a copy that carries it in
     * {@code layout.room.code}; an existing room name is preserved, and the
     * definition name is used when the room block was missing altogether. Every
     * other component is carried over unchanged, including hot aisles, racks,
     * server models, servers, temperature, health, cooling, the data input mode,
     * both granularities, room air, rack cooling and the alert policy. The
     * supplied definition is never modified.
     *
     * <p>This fallback belongs to this adapter alone. The strict path, through
     * the {@code DatacenterSiteDefinition} constructor and
     * {@link RoomScopedDatacenterDefinition}, never applies it, not even for a
     * site holding a single room.
     *
     * @param definition traditional single-room definition to adapt
     * @return a site of exactly one room
     *
     * @throws NullPointerException if {@code definition}, its layout or its name
     *         is {@code null}
     * @throws IllegalArgumentException if the declared room code is present but blank,
     *         or if the definition name is blank
     */
    public static DatacenterSiteDefinition fromSingleRoom(DatacenterDefinition definition) {
        Objects.requireNonNull(definition, "definition cannot be null");
        Objects.requireNonNull(definition.layout(), "definition.layout cannot be null");
        return new DatacenterSiteDefinition(definition.name(),
                List.of(new RoomScopedDatacenterDefinition(withResolvedRoom(definition))));
    }

    /** Returns the definition itself when it already identifies its room, or a copy that does. */
    private static DatacenterDefinition withResolvedRoom(DatacenterDefinition definition) {
        RoomDefinition room = definition.layout().room();
        if (room != null && room.code() != null) {
            if (room.code().isBlank())
                throw new IllegalArgumentException("definition.layout.room.code cannot be blank");
            return definition;
        }
        String roomName = room == null ? definition.name() : room.name();
        DatacenterLayoutDefinition layout = new DatacenterLayoutDefinition(
                new RoomDefinition(FALLBACK_ROOM_CODE, roomName),
                definition.layout().hotAisles(),
                definition.layout().racks()
        );
        return new DatacenterDefinition(
                definition.name(),
                layout,
                definition.serverModels(),
                definition.servers(),
                definition.temperature(),
                definition.health(),
                definition.cooling(),
                definition.dataInputMode(),
                definition.powerInputGranularity(),
                definition.temperatureInputGranularity(),
                definition.roomAirTemperature(),
                definition.rackCooling(),
                definition.alertPolicy()
        );
    }
}

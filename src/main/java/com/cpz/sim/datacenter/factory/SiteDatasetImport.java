package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Everything one run reads from disk, imported in full before any of it is used.
 *
 * <p>A site is imported as a whole or not at all. This value only ever exists for a run whose every
 * replayed room was read, linked, validated and found to carry its authoritative metric; a single
 * unresolved diagnostic anywhere produces a {@link SiteDatasetImportException} instead, and no room
 * is started. Rooms the plan drives synthetically have no entry here, because there is nothing to
 * import for them.
 *
 * @param plan the plan these imports were read for
 * @param roomsByCode the imported rooms, unmodifiable and in the order the plan names them
 *
 * @author CPZ
 */
record SiteDatasetImport(SiteDatasetPlan plan, Map<RoomCode, RoomDatasetImport> roomsByCode) {

    /**
     * @throws NullPointerException if either component is {@code null}, or if the map holds a
     *         {@code null} key or value
     */
    SiteDatasetImport {
        Objects.requireNonNull(plan, "plan cannot be null");
        Objects.requireNonNull(roomsByCode, "roomsByCode cannot be null");
        Map<RoomCode, RoomDatasetImport> copy = new LinkedHashMap<>();
        for (Map.Entry<RoomCode, RoomDatasetImport> entry : roomsByCode.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "roomsByCode cannot contain a null room code");
            Objects.requireNonNull(entry.getValue(), "roomsByCode cannot contain a null import");
            copy.put(entry.getKey(), entry.getValue());
        }
        roomsByCode = Collections.unmodifiableMap(copy);
    }

    /**
     * The import of one room, when that room replays a workbook.
     *
     * @param room the room to read
     * @return its import, or empty when the plan drives that room synthetically or does not name it
     */
    Optional<RoomDatasetImport> of(RoomCode room) {
        return Optional.ofNullable(roomsByCode.get(Objects.requireNonNull(room, "room cannot be null")));
    }

    /**
     * How many rooms of this run were read from a workbook.
     *
     * @return the number of imported rooms
     */
    int importedRoomCount() {
        return roomsByCode.size();
    }
}

package com.cpz.sim.datacenter.config.validation;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates every room of a site with the physical rules of a single datacenter.
 *
 * <p>Loading and validating are separate steps. A site reaches this validator already built, so its
 * rooms exist, carry unique codes and keep their declaration order; what remains to check is whether
 * each room is physically coherent.
 *
 * <p><b>Isolation.</b> Each room is validated against its own definition only. A rack, server model,
 * server, hot aisle, cooling zone or cooling unit of one room never resolves a reference of another,
 * and repeating local identifiers across rooms is valid. The uniqueness of cooling unit codes also
 * stays scoped to a single room, exactly as {@link DatacenterConfigValidator} defines it. No rule is
 * duplicated here and none is invented between rooms.
 *
 * <p><b>Accumulation.</b> The rooms are visited once, in declaration order, and a failing room does
 * not stop the ones after it. Every diagnostic is reported, prefixed with the zero-based index and
 * the exact code of its room, as in {@code rooms[1] (room code 'ROOM-02'): <diagnostic>}. The text
 * and the order produced for a room are preserved as they are, and two rooms reporting the same
 * local problem both keep their entry.
 *
 * <p>This validator holds no mutable state, so one instance can be reused for any number of sites.
 * It does not modify the definitions it inspects and builds no simulation model.
 *
 * @author CPZ
 */
public final class DatacenterSiteConfigValidator {

    private final DatacenterConfigValidator roomValidator = new DatacenterConfigValidator();

    /**
     * Validates a complete site.
     *
     * <p>Returns normally when every room is valid.
     *
     * @param site site to validate
     *
     * @throws DatacenterConfigValidationException if {@code site} is {@code null}, or if any room is
     *         invalid, carrying the diagnostics of every failing room joined by the system line
     *         separator
     */
    public void validate(DatacenterSiteDefinition site) {
        if (site == null) throw new DatacenterConfigValidationException("Datacenter site definition cannot be null");
        List<RoomScopedDatacenterDefinition> rooms = site.rooms();
        List<String> diagnostics = new ArrayList<>();
        for (int index = 0; index < rooms.size(); index++) {
            RoomScopedDatacenterDefinition room = rooms.get(index);
            String context = "rooms[" + index + "] (room code '" + room.roomCode().value() + "'): ";
            for (String diagnostic : roomValidator.diagnostics(room.definition()))
                diagnostics.add(context + diagnostic);
        }
        if (!diagnostics.isEmpty())
            throw new DatacenterConfigValidationException(String.join(System.lineSeparator(), diagnostics));
    }
}

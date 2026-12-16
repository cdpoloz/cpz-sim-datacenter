package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.config.validation.DatacenterSiteConfigValidator;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds one independent physical model per room of a site.
 *
 * <p>Each room becomes its own {@link Datacenter}, with its own racks and servers. Rooms keep their local
 * identities untouched, so two of them may repeat every column, rack code and slot; the room context is
 * supplied by the {@link RoomCode} key of the result, not by changing the models.
 *
 * <p><b>Validation first.</b> The whole site is validated before any room is built, so a site with an
 * invalid room produces no model at all and the complete set of diagnostics of every failing room. The
 * rooms are then built with the same construction the single-room path uses, and no definition is
 * validated twice.
 *
 * <p><b>What the result protects.</b> The returned map is an unmodifiable view in declaration order, with
 * one entry per room. Its <em>structure</em> is fixed: entries cannot be added, replaced or removed. The
 * models it holds are the live, mutable runtime models, exactly as
 * {@link DatacenterFactory#create(com.cpz.sim.datacenter.config.definition.DatacenterDefinition)} returns
 * them, and mutating one room never reaches another.
 *
 * <p>Every call builds new instances, so two calls on the same site share no mutable state, even when the
 * definitions share input lists or values. The supplied site is never modified.
 *
 * <p>This factory holds no mutable state and can be reused for any number of sites. It creates no engine,
 * no system and no input source: that is the work of later stages.
 *
 * @author CPZ
 */
public final class DatacenterSiteFactory {

    private final DatacenterSiteConfigValidator validator = new DatacenterSiteConfigValidator();
    private final DatacenterFactory roomFactory = new DatacenterFactory();

    /**
     * Builds the physical model of every room of a site.
     *
     * @param site site to build
     * @return an unmodifiable map in declaration order, keyed by
     *         {@link RoomScopedDatacenterDefinition#roomCode()}, holding one new model per room
     *
     * @throws IllegalArgumentException if {@code site} is {@code null}
     * @throws DatacenterConfigValidationException if any room of the site is invalid, carrying the
     *         diagnostics of every failing room
     * @throws DatacenterBuildException if a validated room cannot be built, naming its zero-based index
     *         and its room code and keeping the original failure as the cause
     */
    public Map<RoomCode, Datacenter> create(DatacenterSiteDefinition site) {
        if (site == null) throw new IllegalArgumentException("site cannot be null");
        validator.validate(site);
        List<RoomScopedDatacenterDefinition> rooms = site.rooms();
        Map<RoomCode, Datacenter> models = new LinkedHashMap<>();
        for (int index = 0; index < rooms.size(); index++) {
            RoomScopedDatacenterDefinition room = rooms.get(index);
            models.put(room.roomCode(), buildRoom(room, index));
        }
        return Collections.unmodifiableMap(models);
    }

    /** Builds one already validated room, adding its position and code to a build failure. */
    private Datacenter buildRoom(RoomScopedDatacenterDefinition room, int index) {
        try {
            return roomFactory.createValidated(room.definition());
        } catch (DatacenterBuildException exception) {
            throw new DatacenterBuildException("rooms[" + index + "] (room code '" + room.roomCode().value()
                    + "'): " + exception.getMessage(), exception);
        }
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;

import java.util.Objects;

/**
 * A room that keeps generating its own inputs, as every run did before datasets existed.
 *
 * @param mode the effective input mode; all three are admitted
 *
 * @author CPZ
 */
record SyntheticRoomSource(DatacenterDataInputMode mode) implements RoomDatasetSource {

    /**
     * @throws NullPointerException if {@code mode} is {@code null}
     */
    SyntheticRoomSource {
        Objects.requireNonNull(mode, "mode cannot be null");
    }

    @Override
    public boolean isReplay() {
        return false;
    }
}

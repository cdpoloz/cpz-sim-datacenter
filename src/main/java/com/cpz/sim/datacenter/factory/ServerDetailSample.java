package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;

import java.util.Objects;

/**
 * Everything one retained publication says about one server.
 *
 * <p>Three captures describe a server and none of them describes it fully: energy carries its idle,
 * maximum and current power, temperature carries its reading and the power the thermal model used,
 * and health carries its status, its alerts and its protection state. This sample puts the three
 * side by side <b>without reducing them</b>: no figure is recomputed, dropped or averaged, and the
 * records are the ones the capture already published.
 *
 * <p>It exists only while the tick is in the full window. Nothing of this detail survives the
 * projection into the reduced series.
 *
 * @param energy      what the energy capture says about the server
 * @param temperature what the temperature capture says
 * @param health      what the health capture says
 */
record ServerDetailSample(
        ServerEnergySnapshot energy,
        ServerTemperatureSnapshot temperature,
        ServerHealthSnapshot health
) {

    ServerDetailSample {
        Objects.requireNonNull(energy, "energy cannot be null");
        Objects.requireNonNull(temperature, "temperature cannot be null");
        Objects.requireNonNull(health, "health cannot be null");
        ServerLocation location = energy.location();
        if (!location.equals(temperature.location()) || !location.equals(health.location()))
            throw new IllegalArgumentException("the three captures must describe one server: energy="
                    + location.code() + ", temperature=" + temperature.location().code()
                    + ", health=" + health.location().code());
    }

    /**
     * @return where the server stands inside its room
     */
    ServerLocation location() {
        return energy.location();
    }
}

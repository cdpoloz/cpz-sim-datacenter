package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.health.ServerAlertReason;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.health.ServerHealthState;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.temperature.ServerThermalState;
import com.cpz.sim.foundation.engine.Simulatable;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Derives the health status of every installed server from its current
 * utilization and representative internal temperature.
 *
 * <p>This system must run after {@link WorkloadSystem},
 * {@link PowerConsumptionSystem}, and {@link TemperatureSystem} so it evaluates
 * values calculated for the current simulation tick, and before
 * {@link EnergyConsumptionSystem} in the causal pipeline.
 *
 * <p>Status priority is:
 *
 * <pre>
 * OFFLINE &gt; ALERT &gt; OK
 * </pre>
 *
 * <p>An offline server is never changed automatically to {@code ALERT} or
 * {@code OK}.
 *
 * <p>Health states are stored per {@link ServerLocation}, so two different
 * physical positions that render the same {@code ServerLocation#code()} keep
 * independent health. The code-based accessor remains available: it resolves a
 * unique code, returns {@code null} for an unknown one as before, and rejects an
 * ambiguous one with an {@link IllegalArgumentException} that points to the
 * location-based accessor.
 *
 * @author CPZ
 */
public class ServerHealthSystem implements Simulatable {

    private final Datacenter datacenter;
    private final TemperatureSystem temperatureSystem;
    private final ServerHealthOptions options;
    private final Map<ServerLocation, ServerHealthState> healthStates = new HashMap<>();
    private final ServerCodeIndex serverCodeIndex = new ServerCodeIndex();

    public ServerHealthSystem(Datacenter datacenter, TemperatureSystem temperatureSystem, ServerHealthOptions options) {
        this.datacenter = Objects.requireNonNull(datacenter, "datacenter must not be null.");
        this.temperatureSystem = Objects.requireNonNull(temperatureSystem, "temperatureSystem must not be null.");
        this.options = Objects.requireNonNull(options, "options must not be null.");
        initializeHealthStates();
    }

    private void initializeHealthStates() {
        for (Server server : datacenter.getServers()) {
            ServerLocation location = server.getLocation();
            ServerHealthState previous = healthStates.put(location, createHealthState(location));
            if (previous != null)
                throw new IllegalArgumentException("Duplicate server location found while initializing health states: " + location);
            serverCodeIndex.add(location);
        }
    }

    private ServerHealthState createHealthState(ServerLocation location) {
        return new ServerHealthState(requireNonBlank(location.code(), "server.code"));
    }

    /** Returns the stored state, registering a server observed after initialization. */
    private ServerHealthState healthStateOf(ServerLocation location) {
        ServerHealthState state = healthStates.get(location);
        if (state != null) return state;
        state = createHealthState(location);
        healthStates.put(location, state);
        serverCodeIndex.add(location);
        return state;
    }

    @Override
    public void update(SimulationTick simulationTick) {
        Objects.requireNonNull(simulationTick, "tick must not be null.");
        for (Server server : datacenter.getServers()) {
            ServerHealthState healthState = healthStateOf(server.getLocation());
            if (server.getStatus() == HardwareStatus.OFFLINE) {
                healthState.clearAlertReasons();
                continue;
            }
            updateUtilizationAlert(server, healthState);
            updateTemperatureAlert(server, healthState);
            server.setStatus(healthState.hasAlertReasons() ? HardwareStatus.ALERT : HardwareStatus.OK);
        }
    }

    private void updateUtilizationAlert(Server server, ServerHealthState healthState) {
        healthState.updateAlertReason(ServerAlertReason.HIGH_UTILIZATION, server.getUtilization(), options.utilizationThreshold());
    }

    private void updateTemperatureAlert(Server server, ServerHealthState healthState) {
        ServerThermalState thermalState = temperatureSystem.getThermalStateAt(server.getLocation());
        if (thermalState == null)
            throw new IllegalStateException("Missing thermal state for server: " + server.getCode());
        healthState.updateTemperature(thermalState.getTemperatureCelsius(), options);
    }

    /**
     * Returns the health state of the server identified by a server code.
     *
     * @param serverCode non-blank server code
     * @return the health state, or {@code null} when no installed server produces
     *         that code
     * @throws IllegalArgumentException if {@code serverCode} is blank, or if more
     *         than one installed server location produces it
     */
    public ServerHealthState getHealthState(String serverCode) {
        ServerLocation location = serverCodeIndex.resolve(requireNonBlank(serverCode, "serverCode"));
        return location == null ? null : healthStates.get(location);
    }

    /**
     * Returns the health state of the server installed at a physical location.
     *
     * <p>Equal locations resolve to the same state, so a caller may rebuild the
     * location instead of holding the original instance.</p>
     *
     * @param location physical server location
     * @return the health state, or {@code null} when no state exists for it
     */
    public ServerHealthState getHealthStateAt(ServerLocation location) {
        Objects.requireNonNull(location, "location must not be null.");
        return healthStates.get(location);
    }

    /**
     * Returns the current health state of all installed servers.
     */
    public Collection<ServerHealthState> getHealthStates() {
        return Collections.unmodifiableCollection(healthStates.values());
    }

    /**
     * Returns the current health state of all installed servers indexed by
     * physical location.
     *
     * <p>Unlike {@link #getHealthStates()}, this view stays unambiguous when two
     * installed servers produce the same server code.</p>
     */
    public Map<ServerLocation, ServerHealthState> getHealthStatesByLocation() {
        return Collections.unmodifiableMap(healthStates);
    }

    @Override
    public void reset() {
        for (Server server : datacenter.getServers()) {
            healthStateOf(server.getLocation()).clearAlertReasons();
            if (server.getStatus() != HardwareStatus.OFFLINE) server.setStatus(HardwareStatus.OK);
        }
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be null or blank.");
        return value;
    }

}

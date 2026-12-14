package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerThermalProperties;
import com.cpz.sim.datacenter.temperature.ConstantServerTemperatureReferenceProvider;
import com.cpz.sim.datacenter.temperature.ServerTemperatureModel;
import com.cpz.sim.datacenter.temperature.ServerTemperatureReferenceProvider;
import com.cpz.sim.datacenter.temperature.ServerThermalState;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.foundation.engine.Simulatable;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.*;

/**
 * Advances the simplified per-server thermal state for each simulation tick.
 *
 * <p>This system reads the current server power already computed by
 * {@link PowerConsumptionSystem} and updates a representative internal server
 * temperature for each installed server. The external reference temperature
 * used by the thermal model is supplied independently for every server through
 * a {@link ServerTemperatureReferenceProvider}.</p>
 *
 * <p>Thermal capacity and heat dissipation are resolved per server from
 * {@link com.cpz.sim.datacenter.model.ServerConfig#thermalProperties()} first,
 * falling back to the global {@link TemperatureSystemOptions}. The initial
 * server temperature always comes from the global options.</p>
 *
 * <p>Thermal states are stored per {@link ServerLocation}, so two different
 * physical positions that render the same {@code ServerLocation#code()} keep
 * independent temperatures. The code-based accessors remain available: they
 * resolve a unique code, return {@code null} or reject an unknown one as
 * before, and reject an ambiguous one with an {@link IllegalArgumentException}
 * that points to the location-based accessors.</p>
 *
 * @author CPZ
 */
public final class TemperatureSystem implements Simulatable {

    private final Datacenter datacenter;
    private final TemperatureSystemOptions options;
    private final ServerTemperatureModel temperatureModel;
    private final Map<ServerLocation, ServerThermalState> thermalStates = new HashMap<>();
    private final ServerCodeIndex serverCodeIndex = new ServerCodeIndex();
    private final ServerTemperatureReferenceProvider temperatureReferenceProvider;

    /**
     * Creates a temperature system using the globally configured ambient
     * temperature as the reference temperature for every server.
     */
    public TemperatureSystem(
            Datacenter datacenter,
            TemperatureSystemOptions options,
            ServerTemperatureModel temperatureModel
    ) {
        this(
                datacenter,
                options,
                temperatureModel,
                defaultTemperatureReferenceProvider(options)
        );
    }

    /**
     * Creates a temperature system using an external reference-temperature
     * provider.
     *
     * <p>The provider is consulted independently for every installed server on
     * every simulation tick.</p>
     */
    public TemperatureSystem(
            Datacenter datacenter,
            TemperatureSystemOptions options,
            ServerTemperatureModel temperatureModel,
            ServerTemperatureReferenceProvider temperatureReferenceProvider
    ) {
        this.datacenter = Objects.requireNonNull(datacenter, "datacenter must not be null.");
        this.options = Objects.requireNonNull(options, "options must not be null.");
        this.temperatureModel = Objects.requireNonNull(temperatureModel, "temperatureModel must not be null.");
        this.temperatureReferenceProvider = Objects.requireNonNull(temperatureReferenceProvider, "temperatureReferenceProvider must not be null.");
        initializeThermalStates();
    }



    private void initializeThermalStates() {
        for (Server server : datacenter.getServers()) {
            ServerLocation location = server.getLocation();
            ServerThermalState previous = thermalStates.put(location, createThermalState(location));
            if (previous != null)
                throw new IllegalArgumentException("Duplicate server location found while initializing thermal states: " + location);
            serverCodeIndex.add(location);
        }
    }

    private ServerThermalState createThermalState(ServerLocation location) {
        return new ServerThermalState(
                requireNonBlank(location.code(), "server.code"),
                options.defaultInitialTemperatureCelsius()
        );
    }

    /** Registers a server observed after initialization, keeping the code index current. */
    private ServerThermalState registerThermalState(ServerLocation location) {
        ServerThermalState state = createThermalState(location);
        thermalStates.put(location, state);
        serverCodeIndex.add(location);
        return state;
    }

    @Override
    public void update(SimulationTick tick) {
        Objects.requireNonNull(tick, "tick must not be null.");
        double deltaSeconds = tick.deltaSeconds();
        for (Server server : datacenter.getServers()) {
            ServerLocation location = server.getLocation();
            ServerThermalState state = thermalStates.get(location);
            if (state == null) state = registerThermalState(location);
            double currentPowerWatts = server.getCurrentPowerWatts();
            double referenceTemperatureCelsius = temperatureReferenceProvider.temperatureCelsiusFor(server);
            if (!Double.isFinite(referenceTemperatureCelsius))
                throw new IllegalStateException("temperatureReferenceProvider returned a non-finite temperature for server: " + server.getCode());
            TemperatureSystemOptions effectiveOptions = resolveEffectiveOptions(server, referenceTemperatureCelsius);
            double nextTemperature = temperatureModel.nextTemperatureCelsius(
                    state.getTemperatureCelsius(),
                    currentPowerWatts,
                    deltaSeconds,
                    effectiveOptions
            );
            state.setTemperatureCelsius(nextTemperature);
        }
    }

    private TemperatureSystemOptions resolveEffectiveOptions(Server server, double referenceTemperatureCelsius) {
        ServerThermalProperties thermalProperties = server.getConfig().thermalProperties();
        double thermalCapacityJoulesPerCelsius =
                thermalProperties != null
                        ? thermalProperties.thermalCapacityJoulesPerCelsius()
                        : options.thermalCapacityJoulesPerCelsius();
        double heatDissipationWattsPerCelsius =
                thermalProperties != null
                        ? thermalProperties.heatDissipationWattsPerCelsius()
                        : options.heatDissipationWattsPerCelsius();
        return new TemperatureSystemOptions(
                referenceTemperatureCelsius,
                options.defaultInitialTemperatureCelsius(),
                thermalCapacityJoulesPerCelsius,
                heatDissipationWattsPerCelsius
        );
    }

    /** Identifies the state store and options used by an optional coupled thermal pipeline. */
    public boolean uses(Datacenter datacenter, TemperatureSystemOptions options) {
        return this.datacenter == datacenter && this.options.equals(options);
    }

    /**
     * Returns the thermal state of the server identified by a server code.
     *
     * @param serverCode non-blank server code
     * @return the thermal state, or {@code null} when no installed server
     *         produces that code
     * @throws IllegalArgumentException if {@code serverCode} is blank, or if more
     *         than one installed server location produces it
     */
    public ServerThermalState getThermalState(String serverCode) {
        ServerLocation location = serverCodeIndex.resolve(requireNonBlank(serverCode, "serverCode"));
        return location == null ? null : thermalStates.get(location);
    }

    /**
     * Returns the thermal state of the server installed at a physical location.
     *
     * <p>Equal locations resolve to the same state, so a caller may rebuild the
     * location instead of holding the original instance.</p>
     *
     * @param location physical server location
     * @return the thermal state, or {@code null} when no state exists for it
     */
    public ServerThermalState getThermalStateAt(ServerLocation location) {
        Objects.requireNonNull(location, "location must not be null.");
        return thermalStates.get(location);
    }

    /**
     * Sets the current thermal state of an installed server directly.
     *
     * <p>This method is intended for temperature-driven simulations where a
     * telemetry adapter supplies measured temperatures instead of deriving them
     * from server power.</p>
     *
     * <p>An ambiguous code is rejected and no state is written.</p>
     *
     * @param serverCode server code
     * @param temperatureCelsius temperature in degrees Celsius
     * @throws IllegalArgumentException if the code is blank, unknown or ambiguous,
     *         or if the temperature is not finite
     */
    public void setTemperatureCelsius(String serverCode, double temperatureCelsius) {
        String code = requireNonBlank(serverCode, "serverCode");
        if (!Double.isFinite(temperatureCelsius))
            throw new IllegalArgumentException("temperatureCelsius must be finite");
        ServerLocation location = serverCodeIndex.resolve(code);
        ServerThermalState state = location == null ? null : thermalStates.get(location);
        if (state == null)
            throw new IllegalArgumentException("Unknown server code: " + code);
        state.setTemperatureCelsius(temperatureCelsius);
    }

    /**
     * Sets the current thermal state of the server installed at a physical
     * location.
     *
     * @param location physical server location
     * @param temperatureCelsius temperature in degrees Celsius
     * @throws IllegalArgumentException if no state exists for the location, or if
     *         the temperature is not finite
     */
    public void setTemperatureCelsiusAt(ServerLocation location, double temperatureCelsius) {
        Objects.requireNonNull(location, "location must not be null.");
        if (!Double.isFinite(temperatureCelsius))
            throw new IllegalArgumentException("temperatureCelsius must be finite");
        ServerThermalState state = thermalStates.get(location);
        if (state == null)
            throw new IllegalArgumentException("Unknown server location: " + location);
        state.setTemperatureCelsius(temperatureCelsius);
    }

    /**
     * Returns the current thermal state of all installed servers.
     */
    public Collection<ServerThermalState> getThermalStates() {
        return Collections.unmodifiableCollection(thermalStates.values());
    }

    /**
     * Returns the current thermal state of all installed servers indexed by
     * physical location.
     *
     * <p>Unlike {@link #getThermalStates()}, this view stays unambiguous when two
     * installed servers produce the same server code.</p>
     */
    public Map<ServerLocation, ServerThermalState> getThermalStatesByLocation() {
        return Collections.unmodifiableMap(thermalStates);
    }

    @Override
    public void reset() {
        thermalStates.clear();
        serverCodeIndex.clear();
        initializeThermalStates();
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be null or blank.");
        return value;
    }

    private static ServerTemperatureReferenceProvider defaultTemperatureReferenceProvider(TemperatureSystemOptions options) {
        Objects.requireNonNull(options, "options must not be null.");
        return new ConstantServerTemperatureReferenceProvider(options.ambientTemperatureCelsius());
    }
}

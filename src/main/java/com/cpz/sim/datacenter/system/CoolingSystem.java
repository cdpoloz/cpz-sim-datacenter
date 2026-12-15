package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.cooling.CoolingConfiguration;
import com.cpz.sim.datacenter.cooling.CoolingTickInput;
import com.cpz.sim.datacenter.cooling.CoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.CoolingUnitState;
import com.cpz.sim.datacenter.cooling.CoolingZoneDefinition;
import com.cpz.sim.datacenter.cooling.CoolingZoneInfluence;
import com.cpz.sim.datacenter.cooling.ExhaustCoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.ServerHeatLoad;
import com.cpz.sim.datacenter.cooling.SupplyCoolingUnitDefinition;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.temperature.RoomAirCoolingPath;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Manages the operational state and simulation of the configured cooling
 * units and zones.
 *
 * <p>The system owns the current enabled state of every cooling unit.
 * Definitions remain immutable and describe only permanent characteristics.</p>
 *
 * <p>Commands such as {@link #setEnabled(String, boolean)} affect subsequent
 * simulation ticks. Snapshots already produced by the system remain
 * immutable.</p>
 *
 * @author CPZ
 */
public final class CoolingSystem {

    private final CoolingConfiguration configuration;
    private final Map<String, CoolingUnitDefinition> definitionsByUnitCode;
    private final Map<String, CoolingUnitState> statesByUnitCode;
    private final Map<ServerLocation, String> zoneCodeByServerLocation;
    private final Map<String, Double> zoneAirTemperatureByZoneCode;
    private final Map<String, Double> recirculationFractionByZoneCode;

    /**
     * Creates a cooling system from the given configuration.
     *
     * <p>Each operational state is initialized from
     * {@link CoolingUnitDefinition#initiallyEnabled()}.</p>
     *
     * @param configuration complete cooling-system configuration
     *
     * @throws NullPointerException if {@code configuration} is {@code null}
     */
    public CoolingSystem(CoolingConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "configuration must not be null");
        this.definitionsByUnitCode = new LinkedHashMap<>();
        this.statesByUnitCode = new LinkedHashMap<>();
        this.zoneCodeByServerLocation = new HashMap<>();
        this.zoneAirTemperatureByZoneCode = new LinkedHashMap<>();
        for (CoolingUnitDefinition definition : configuration.units()) {
            definitionsByUnitCode.put(definition.code(), definition);
            statesByUnitCode.put(definition.code(), new CoolingUnitState(definition.code(), definition.initiallyEnabled()));
        }
        for (CoolingZoneDefinition zone : configuration.zones()) {
            zoneAirTemperatureByZoneCode.put(zone.code(), configuration.options().initialInletAirTemperatureCelsius());
            for (ServerLocation location : zone.serverLocations()) zoneCodeByServerLocation.put(location, zone.code());
        }
        this.recirculationFractionByZoneCode = new LinkedHashMap<>();
        for (CoolingZoneDefinition zone : configuration.zones()) {
            zoneAirTemperatureByZoneCode.put(zone.code(), configuration.options().initialInletAirTemperatureCelsius());
            for (ServerLocation location : zone.serverLocations()) zoneCodeByServerLocation.put(location, zone.code());
        }
        for (CoolingZoneDefinition zone : configuration.zones()) {
            ZoneCoolingResources resources = calculateZoneCoolingResources(zone.code());
            double initialRecirculationFraction =
                    calculateTargetRecirculationFraction(resources.supplyAirflowCubicMetersPerSecond(), resources.exhaustAirflowCubicMetersPerSecond());
            recirculationFractionByZoneCode.put(zone.code(), initialRecirculationFraction);
        }
    }

    /**
     * Processes one cooling-system tick.
     *
     * <p>The method aggregates server heat by zone and calculates the airflow,
     * cooling capacity, cooling deficit and air temperatures produced by the
     * cooling units that are enabled for this tick.</p>
     *
     * @param input thermal load processed during the tick
     * @return immutable cooling snapshot
     *
     * @throws NullPointerException if {@code input} is {@code null}
     * @throws IllegalArgumentException if a heat load references a server
     *         location not assigned to any configured cooling zone, or if the
     *         same server location occurs more than once
     */
    public CoolingSnapshot tick(CoolingTickInput input) {
        Objects.requireNonNull(input, "input must not be null");
        Map<String, Double> generatedHeatByZone = aggregateGeneratedHeatByZone(input.serverHeatLoads());
        List<CoolingUnitSnapshot> unitSnapshots = createUnitSnapshots();
        //List<CoolingZoneSnapshot> zoneSnapshots = createZoneSnapshots(generatedHeatByZone);
        List<CoolingZoneSnapshot> zoneSnapshots = createZoneSnapshots(generatedHeatByZone, input.deltaSeconds());
        return new CoolingSnapshot(input.tickIndex(), unitSnapshots, zoneSnapshots);
    }

    /**
     * Returns the immutable configuration used by this system.
     *
     * @return cooling-system configuration
     */
    public CoolingConfiguration configuration() {
        return configuration;
    }

    /**
     * Returns whether the requested cooling unit is enabled.
     *
     * @param unitCode cooling-unit code
     * @return {@code true} if the unit is enabled
     *
     * @throws NullPointerException if {@code unitCode} is {@code null}
     * @throws IllegalArgumentException if no unit has the requested code
     */
    public boolean isEnabled(String unitCode) {
        return stateOf(unitCode).enabled();
    }

    /**
     * Sets the enabled state of a cooling unit.
     *
     * <p>If the unit already has the requested state, this method has no
     * observable effect.</p>
     *
     * @param unitCode cooling-unit code
     * @param enabled requested enabled state
     *
     * @throws NullPointerException if {@code unitCode} is {@code null}
     * @throws IllegalArgumentException if no unit has the requested code
     */
    public void setEnabled(String unitCode, boolean enabled) {
        CoolingUnitState currentState = stateOf(unitCode);
        statesByUnitCode.put(unitCode, currentState.withEnabled(enabled));
    }

    /**
     * Enables a cooling unit.
     *
     * @param unitCode cooling-unit code
     */
    public void enable(String unitCode) {
        setEnabled(unitCode, true);
    }

    /**
     * Disables a cooling unit.
     *
     * @param unitCode cooling-unit code
     */
    public void disable(String unitCode) {
        setEnabled(unitCode, false);
    }

    /**
     * Inverts the enabled state of a cooling unit.
     *
     * @param unitCode cooling-unit code
     * @return the new enabled state
     */
    public boolean toggle(String unitCode) {
        CoolingUnitState newState = stateOf(unitCode).toggled();
        statesByUnitCode.put(unitCode, newState);
        return newState.enabled();
    }

    /**
     * Restores every cooling unit to the enabled state declared by its
     * immutable definition.
     *
     * <p>Any operational changes made through enable, disable, setEnabled or
     * toggle are discarded.</p>
     */
    public void reset() {
        for (CoolingUnitDefinition definition : configuration.units())
            statesByUnitCode.put(definition.code(), new CoolingUnitState(definition.code(), definition.initiallyEnabled()));
        for (CoolingZoneDefinition zone : configuration.zones())
            zoneAirTemperatureByZoneCode.put(zone.code(), configuration.options().initialInletAirTemperatureCelsius());
        recirculationFractionByZoneCode.clear();
        for (CoolingZoneDefinition zone : configuration.zones()) {
            ZoneCoolingResources resources = calculateZoneCoolingResources(zone.code());
            recirculationFractionByZoneCode.put(zone.code(), calculateTargetRecirculationFraction(resources.supplyAirflowCubicMetersPerSecond(), resources.exhaustAirflowCubicMetersPerSecond()));
        }
    }

    /**
     * Returns the current immutable state of a cooling unit.
     *
     * @param unitCode cooling-unit code
     * @return current cooling-unit state
     */
    public CoolingUnitState stateOf(String unitCode) {
        Objects.requireNonNull(unitCode, "unitCode must not be null");
        CoolingUnitState state = statesByUnitCode.get(unitCode);
        if (state == null) throw new IllegalArgumentException("unknown cooling-unit code: " + unitCode);
        return state;
    }

    /**
     * Returns the immutable definition of a cooling unit.
     *
     * @param unitCode cooling-unit code
     * @return cooling-unit definition
     */
    public CoolingUnitDefinition definitionOf(String unitCode) {
        Objects.requireNonNull(unitCode, "unitCode must not be null");
        CoolingUnitDefinition definition = definitionsByUnitCode.get(unitCode);
        if (definition == null) throw new IllegalArgumentException("unknown cooling-unit code: " + unitCode);
        return definition;
    }

    private Map<String, Double> aggregateGeneratedHeatByZone(List<ServerHeatLoad> serverHeatLoads) {
        Map<String, Double> result = new LinkedHashMap<>();
        for (CoolingZoneDefinition zone : configuration.zones()) result.put(zone.code(), 0.0);
        Set<ServerLocation> encounteredLocations = new HashSet<>();
        for (ServerHeatLoad heatLoad : serverHeatLoads) {
            ServerLocation location = heatLoad.serverLocation();
            if (!encounteredLocations.add(location))
                throw new IllegalArgumentException("cooling input must not contain duplicate server locations: " + location);
            String zoneCode = zoneCodeByServerLocation.get(location);
            if (zoneCode == null)
                throw new IllegalArgumentException("server location is not assigned to a cooling zone: " + location);
            result.merge(zoneCode, heatLoad.generatedHeatWatts(), Double::sum);
        }
        return result;
    }

    /**
     * Read-only cold-air paths for the separate coupled room model. This does
     * not advance zone-air temperatures or recirculation state. The existing
     * balance-based recirculation target reduces supply flow; extraction assists
     * return flow and does not remove heat a second time. Influence weights
     * partition each supply unit's flow and capacity across the room.
     */
    public List<RoomAirCoolingPath> roomAirCoolingPaths() {
        return captureCoupledRoomCooling().paths();
    }

    /** Reads unit state without advancing any thermal state. */
    public List<CoolingUnitSnapshot> currentUnitSnapshots() {
        return List.copyOf(createUnitSnapshots());
    }

    /**
     * Captures the room cooling equipment for one coupled tick, requiring the
     * influence weights of every unit to partition the room.
     *
     * <p>The coupled model consumes a single capture per tick, so this
     * requirement applies to it alone. Standalone operations such as
     * {@link #tick(CoolingTickInput)} and
     * {@link #snapshotForMixedRoom(CoolingTickInput, double)} keep accepting
     * other distributions.</p>
     *
     * @return immutable capture of the current equipment state
     *
     * @throws IllegalArgumentException if the influence weights of a unit do not
     *         sum to 1
     */
    RoomCoolingTickCapture captureCoupledRoomCooling() {
        for (CoolingUnitDefinition unit : configuration.units()) {
            double totalWeight = unit.influences().stream().mapToDouble(CoolingZoneInfluence::weight).sum();
            if (Math.abs(totalWeight - 1.0) > 1e-9)
                throw new IllegalArgumentException("coupled room model requires cooling influence weights to sum to 1: " + unit.code());
        }
        return captureRoomCooling();
    }

    /**
     * Captures unit states, zone resources, recirculation targets and cold-air
     * paths without advancing any thermal state.
     *
     * <p>The operational state of each unit is read exactly once, while its
     * snapshot is created. Zone resources, recirculation and paths then derive
     * their enablement from those snapshots, indexed in configuration order, so
     * nothing after {@link #createUnitSnapshots()} consults mutable state. The
     * immutable definitions remain the source of weights, nominal parameters and
     * temperatures.</p>
     *
     * @return immutable capture of the current equipment state
     */
    private RoomCoolingTickCapture captureRoomCooling() {
        List<CoolingUnitSnapshot> unitSnapshots = createUnitSnapshots();
        boolean[] enabled = enabledFlagsOf(unitSnapshots);
        double volumetricCapacity = configuration.options().airVolumetricHeatCapacityJoulesPerCubicMeterKelvin();
        List<CoolingUnitDefinition> units = configuration.units();
        List<RoomCoolingTickCapture.Zone> zones = new ArrayList<>();
        for (CoolingZoneDefinition zone : configuration.zones()) {
            ZoneCoolingResources resources = calculateZoneCoolingResources(zone.code(), enabled);
            double recirculation = calculateTargetRecirculationFraction(
                    resources.supplyAirflowCubicMetersPerSecond(), resources.exhaustAirflowCubicMetersPerSecond());
            List<RoomAirCoolingPath> paths = new ArrayList<>();
            for (int index = 0; index < units.size(); index++) {
                if (!(units.get(index) instanceof SupplyCoolingUnitDefinition supply) || !enabled[index]) continue;
                double weight = influenceWeightFor(units.get(index), zone.code());
                if (weight == 0.0) continue;
                paths.add(new RoomAirCoolingPath(
                        volumetricCapacity * supply.ratedAirflowCubicMetersPerSecond() * weight * (1.0 - recirculation),
                        supply.supplyAirTemperatureCelsius(), supply.ratedCoolingCapacityWatts() * weight));
            }
            zones.add(new RoomCoolingTickCapture.Zone(zone.code(), resources.supplyAirflowCubicMetersPerSecond(),
                    resources.exhaustAirflowCubicMetersPerSecond(), resources.availableCoolingCapacityWatts(),
                    recirculation, paths));
        }
        return RoomCoolingTickCapture.of(unitSnapshots, zones);
    }

    /**
     * Returns the enablement of the captured snapshots, aligned by index with
     * {@link CoolingConfiguration#units()}.
     *
     * @param unitSnapshots snapshots created in configuration order
     * @return enablement per configured unit
     */
    private static boolean[] enabledFlagsOf(List<CoolingUnitSnapshot> unitSnapshots) {
        boolean[] enabled = new boolean[unitSnapshots.size()];
        for (int index = 0; index < enabled.length; index++) enabled[index] = unitSnapshots.get(index).enabled();
        return enabled;
    }

    /**
     * Read-only instantaneous projection for a single mixed-room air node.
     * Inlet/exhaust temperatures both represent that same mixed air, not a
     * spatial zone gradient. Used capacity is removal at the final temperature;
     * the coupled ledger separately records energy integrated over the tick.
     */
    public CoolingSnapshot snapshotForMixedRoom(CoolingTickInput input, double temperatureCelsius) {
        requireMixedRoomProjectionInputs(input, temperatureCelsius);
        return snapshotForMixedRoom(captureRoomCooling(), input, temperatureCelsius);
    }

    /**
     * Projects the tick loads of {@code input} onto the equipment already
     * captured for this tick, at the final mixed-room air temperature.
     *
     * <p>Available capacity, deficit, airflow and recirculation are the ones
     * frozen in the capture, so the projection describes the same equipment the
     * solver used.</p>
     *
     * @param capture equipment captured at the start of the tick
     * @param input thermal load processed during the tick
     * @param temperatureCelsius final mixed-room air temperature
     * @return immutable cooling snapshot
     *
     * @throws NullPointerException if {@code capture} or {@code input} is
     *         {@code null}
     * @throws IllegalArgumentException if {@code temperatureCelsius} is not
     *         finite, or if a heat load references a server location not
     *         assigned to any configured cooling zone
     */
    CoolingSnapshot snapshotForMixedRoom(RoomCoolingTickCapture capture, CoolingTickInput input, double temperatureCelsius) {
        Objects.requireNonNull(capture, "capture must not be null");
        requireMixedRoomProjectionInputs(input, temperatureCelsius);
        Map<String, Double> loads = aggregateGeneratedHeatByZone(input.serverHeatLoads());
        List<CoolingZoneSnapshot> zones = new ArrayList<>();
        for (RoomCoolingTickCapture.Zone zone : capture.zones()) {
            double removal = zone.removedHeatWatts(temperatureCelsius);
            zones.add(new CoolingZoneSnapshot(zone.zoneCode(), loads.get(zone.zoneCode()), zone.availableCoolingCapacityWatts(),
                    removal, Math.max(0.0, loads.get(zone.zoneCode()) - removal), zone.supplyAirflowCubicMetersPerSecond(),
                    zone.exhaustAirflowCubicMetersPerSecond(), temperatureCelsius, temperatureCelsius, zone.recirculationFraction()));
        }
        return new CoolingSnapshot(input.tickIndex(), capture.unitSnapshots(), zones);
    }

    private static void requireMixedRoomProjectionInputs(CoolingTickInput input, double temperatureCelsius) {
        Objects.requireNonNull(input, "input must not be null");
        if (!Double.isFinite(temperatureCelsius))
            throw new IllegalArgumentException("mixed-room temperature must be finite");
    }

    private List<CoolingUnitSnapshot> createUnitSnapshots() {
        List<CoolingUnitSnapshot> snapshots = new ArrayList<>();
        for (CoolingUnitDefinition definition : configuration.units()) {
            boolean enabled = stateOf(definition.code()).enabled();
            double currentAirflow = enabled ? definition.ratedAirflowCubicMetersPerSecond() : 0.0;
            double currentElectricalPower = enabled ? definition.ratedElectricalPowerWatts() : 0.0;
            double currentCoolingPower = 0.0;
            if (enabled && definition instanceof SupplyCoolingUnitDefinition supply)
                currentCoolingPower = supply.ratedCoolingCapacityWatts();
            snapshots.add(new CoolingUnitSnapshot(
                    definition.code(),
                    definition.type(),
                    enabled,
                    currentAirflow,
                    currentElectricalPower,
                    currentCoolingPower,
                    definition.ratedElectricalPowerWatts()
            ));
        }
        return snapshots;
    }

    private List<CoolingZoneSnapshot> createZoneSnapshots(Map<String, Double> generatedHeatByZone, double deltaSeconds) {
        List<CoolingZoneSnapshot> snapshots = new ArrayList<>();
        for (CoolingZoneDefinition zone : configuration.zones())
            snapshots.add(createZoneSnapshot(zone, generatedHeatByZone.get(zone.code()), deltaSeconds));
        return snapshots;
    }

    private CoolingZoneSnapshot createZoneSnapshot(CoolingZoneDefinition zone, double generatedHeatWatts, double deltaSeconds) {
        ZoneCoolingResources resources = calculateZoneCoolingResources(zone.code());
        double usedCoolingCapacityWatts = Math.min(generatedHeatWatts, resources.availableCoolingCapacityWatts());
        double coolingDeficitWatts = Math.max(0.0, generatedHeatWatts - resources.availableCoolingCapacityWatts());
        double targetRecirculationFraction =
                calculateTargetRecirculationFraction(
                        resources.supplyAirflowCubicMetersPerSecond(),
                        resources.exhaustAirflowCubicMetersPerSecond()
                );
        double recirculationFraction =
                smoothRecirculationFraction(
                        zone.code(),
                        targetRecirculationFraction,
                        deltaSeconds
                );
        double previousZoneAirTemperatureCelsius =
                zoneAirTemperatureByZoneCode.getOrDefault(zone.code(), configuration.options().initialInletAirTemperatureCelsius());
        ZoneTemperatures temperatures =
                calculateZoneTemperatures(
                        coolingDeficitWatts,
                        resources,
                        previousZoneAirTemperatureCelsius,
                        resources.weightedSupplyTemperatureCelsius(),
                        recirculationFraction,
                        deltaSeconds
                );
        zoneAirTemperatureByZoneCode.put(
                zone.code(),
                temperatures.exhaustAirTemperatureCelsius()
        );
        return new CoolingZoneSnapshot(
                zone.code(),
                generatedHeatWatts,
                resources.availableCoolingCapacityWatts(),
                usedCoolingCapacityWatts,
                coolingDeficitWatts,
                resources.supplyAirflowCubicMetersPerSecond(),
                resources.exhaustAirflowCubicMetersPerSecond(),
                temperatures.inletAirTemperatureCelsius(),
                temperatures.exhaustAirTemperatureCelsius(),
                recirculationFraction
        );
    }

    /**
     * Calculates zone resources from the live operational state.
     *
     * <p>Used by the non-coupled consumers, which keep consulting that state on
     * every call, as they did before the capture existed.</p>
     *
     * @param zoneCode cooling-zone code
     * @return airflow, capacity and weighted supply temperature of the zone
     */
    private ZoneCoolingResources calculateZoneCoolingResources(String zoneCode) {
        List<CoolingUnitDefinition> units = configuration.units();
        boolean[] enabled = new boolean[units.size()];
        for (int index = 0; index < enabled.length; index++) enabled[index] = stateOf(units.get(index).code()).enabled();
        return calculateZoneCoolingResources(zoneCode, enabled);
    }

    /**
     * Shared resource calculation over an already resolved enablement.
     *
     * @param zoneCode cooling-zone code
     * @param enabled enablement per configured unit, in configuration order
     * @return airflow, capacity and weighted supply temperature of the zone
     */
    private ZoneCoolingResources calculateZoneCoolingResources(String zoneCode, boolean[] enabled) {
        double supplyAirflow = 0.0;
        double exhaustAirflow = 0.0;
        double availableCoolingCapacity = 0.0;
        double supplyTemperatureAirflowProduct = 0.0;
        List<CoolingUnitDefinition> units = configuration.units();
        for (int index = 0; index < units.size(); index++) {
            if (!enabled[index]) continue;
            CoolingUnitDefinition definition = units.get(index);
            double influenceWeight = influenceWeightFor(definition, zoneCode);
            if (influenceWeight == 0.0) continue;
            double influencedAirflow = definition.ratedAirflowCubicMetersPerSecond() * influenceWeight;
            if (definition instanceof SupplyCoolingUnitDefinition supply) {
                supplyAirflow += influencedAirflow;
                availableCoolingCapacity += supply.ratedCoolingCapacityWatts() * influenceWeight;
                supplyTemperatureAirflowProduct += supply.supplyAirTemperatureCelsius() * influencedAirflow;
            } else if (definition instanceof ExhaustCoolingUnitDefinition) {
                exhaustAirflow += influencedAirflow;
            }
        }
        double weightedSupplyTemperature
                = supplyAirflow == 0.0
                ? configuration.options().initialInletAirTemperatureCelsius()
                : supplyTemperatureAirflowProduct / supplyAirflow;
        return new ZoneCoolingResources(supplyAirflow, exhaustAirflow, availableCoolingCapacity, weightedSupplyTemperature);
    }

    private double influenceWeightFor(CoolingUnitDefinition definition, String zoneCode) {
        return definition.influences().stream()
                .filter(influence -> influence.zoneCode().equals(zoneCode))
                .mapToDouble(CoolingZoneInfluence::weight)
                .findFirst()
                .orElse(0.0);
    }

    private double calculateTargetRecirculationFraction(double supplyAirflow, double exhaustAirflow) {
        double maximumRecirculationFraction = configuration.options().maximumRecirculationFraction();
        if (supplyAirflow == 0.0 && exhaustAirflow == 0.0) return maximumRecirculationFraction;
        if (supplyAirflow == 0.0 || exhaustAirflow == 0.0) return maximumRecirculationFraction;
        double totalAirflow = supplyAirflow + exhaustAirflow;
        double balancePenalty = Math.abs(supplyAirflow - exhaustAirflow) / totalAirflow;
        double residualRecirculationFraction = configuration.options().residualRecirculationFraction();
        double recirculationFraction = residualRecirculationFraction + balancePenalty * (maximumRecirculationFraction - residualRecirculationFraction);
        return Math.clamp(recirculationFraction, residualRecirculationFraction, maximumRecirculationFraction);
    }

    private double smoothRecirculationFraction(String zoneCode, double targetRecirculationFraction, double deltaSeconds) {
        double previousRecirculationFraction = recirculationFractionByZoneCode.getOrDefault(zoneCode, targetRecirculationFraction);
        double responseTimeSeconds = configuration.options().recirculationResponseTimeSeconds();
        double smoothingFactor = 1.0 - Math.exp(-deltaSeconds / responseTimeSeconds);
        double smoothedRecirculationFraction = previousRecirculationFraction + (targetRecirculationFraction - previousRecirculationFraction) * smoothingFactor;
        recirculationFractionByZoneCode.put(zoneCode, smoothedRecirculationFraction);
        return smoothedRecirculationFraction;
    }

    private ZoneTemperatures calculateZoneTemperatures(
            double coolingDeficitWatts,
            ZoneCoolingResources resources,
            double previousZoneAirTemperatureCelsius,
            double supplyAirTemperatureCelsius,
            double recirculationFraction,
            double deltaSeconds
    ) {
        double supplyAirflow = resources.supplyAirflowCubicMetersPerSecond();
        double exhaustAirflow = resources.exhaustAirflowCubicMetersPerSecond();
        double inletAirTemperature =
                calculateInletAirTemperature(
                        supplyAirflow,
                        previousZoneAirTemperatureCelsius,
                        supplyAirTemperatureCelsius,
                        recirculationFraction
                );
        double heatRemovalAirflow = Math.max(supplyAirflow, exhaustAirflow);
        if (heatRemovalAirflow == 0.0) return calculateStagnantZoneTemperatures(coolingDeficitWatts, previousZoneAirTemperatureCelsius, deltaSeconds);
        double airTemperatureRise = coolingDeficitWatts / (configuration.options().airVolumetricHeatCapacityJoulesPerCubicMeterKelvin() * heatRemovalAirflow);
        double exhaustAirTemperature = inletAirTemperature + airTemperatureRise;
        return new ZoneTemperatures(inletAirTemperature,exhaustAirTemperature);
    }

    private double calculateInletAirTemperature(
            double supplyAirflow,
            double previousZoneAirTemperatureCelsius,
            double supplyAirTemperatureCelsius,
            double recirculationFraction
    ) {
        if (supplyAirflow == 0.0) return previousZoneAirTemperatureCelsius;
        return (supplyAirTemperatureCelsius * (1.0 - recirculationFraction)) + (previousZoneAirTemperatureCelsius * recirculationFraction);
    }

    private ZoneTemperatures calculateStagnantZoneTemperatures(
            double coolingDeficitWatts,
            double previousZoneAirTemperatureCelsius,
            double deltaSeconds
    ) {
        double temperatureRise = coolingDeficitWatts * deltaSeconds / effectiveZoneAirThermalCapacityJoulesPerCelsius();
        double nextZoneAirTemperature = previousZoneAirTemperatureCelsius + temperatureRise;
        return new ZoneTemperatures(previousZoneAirTemperatureCelsius, nextZoneAirTemperature);
    }

    private double effectiveZoneAirThermalCapacityJoulesPerCelsius() {
        return configuration.options().airVolumetricHeatCapacityJoulesPerCubicMeterKelvin() * configuration.options().effectiveZoneAirVolumeCubicMeters();
    }

    private record ZoneCoolingResources(
            double supplyAirflowCubicMetersPerSecond,
            double exhaustAirflowCubicMetersPerSecond,
            double availableCoolingCapacityWatts,
            double weightedSupplyTemperatureCelsius
    ) {
    }

    private record ZoneTemperatures(
            double inletAirTemperatureCelsius,
            double exhaustAirTemperatureCelsius
    ) {
    }
}

package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerThermalProperties;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.cooling.CoolingTickInput;
import com.cpz.sim.datacenter.cooling.ServerHeatLoad;
import com.cpz.sim.datacenter.snapshot.RoomAirTemperatureSnapshot;
import com.cpz.sim.datacenter.temperature.RoomAirCoolingPath;
import com.cpz.sim.datacenter.temperature.RoomAirTemperatureOptions;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.foundation.engine.Simulatable;
import com.cpz.sim.foundation.time.SimulationTick;

import com.cpz.sim.datacenter.cooling.RackCoolingConfiguration;
import com.cpz.sim.datacenter.cooling.RackCoolingUnitDefinition;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.model.RackLocation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Single owner of server/room thermal evolution in power-derived modes.
 * Replaces TemperatureSystem.update and all legacy cooling thermal tick adapters.
 * The existing TemperatureSystem remains the per-server state store consumed by
 * snapshots and health. CoolingSystem supplies controls/resources only.
 *
 * <p>Conservative backward Euler steps of at most one second solve all servers
 * and the room simultaneously. A capped, non-negative cold-air sink prevents
 * cooling below supply temperature in an otherwise unforced room. This is a
 * mixed-air approximation: optional local rack nodes exchange heat with the
 * common room node; it is not a spatial inlet/hot-aisle model.</p>
 *
 * <p>Each update takes a single {@link RoomCoolingTickCapture} of the room
 * equipment before integrating. That capture provides the room electrical
 * power, the cold-air paths handed to the solver and the published projection,
 * so one tick never mixes equipment states. Commands applied after the capture
 * take effect on the following tick.</p>
 */
public final class CoupledRoomTemperatureSystem implements Simulatable {

    private final Datacenter datacenter;
    private final TemperatureSystem serverTemperatures;
    private final TemperatureSystemOptions serverOptions;
    private final RoomAirTemperatureOptions roomOptions;
    private final Optional<CoolingSystem> coolingSystem;
    private final Optional<RackCoolingSystem> rackCoolingSystem;
    private Map<RackLocation, Double> rackAirTemperatures = Map.of();
    private double roomTemperatureCelsius;
    private double consumedItEnergyWh;
    private double consumedRoomCoolingEnergyWh;
    private double consumedRackCoolingEnergyWh;
    private CoupledRoomThermalSnapshot lastSnapshot;
    private CoolingSnapshot lastCoolingSnapshot;

    public CoupledRoomTemperatureSystem(
            Datacenter datacenter,
            TemperatureSystem serverTemperatures,
            TemperatureSystemOptions serverOptions,
            RoomAirTemperatureOptions roomOptions,
            Optional<CoolingSystem> coolingSystem
    ) {
        this(datacenter, serverTemperatures, serverOptions, roomOptions, coolingSystem, Optional.empty());
    }

    public CoupledRoomTemperatureSystem(
            Datacenter datacenter, TemperatureSystem serverTemperatures,
            TemperatureSystemOptions serverOptions, RoomAirTemperatureOptions roomOptions,
            Optional<CoolingSystem> coolingSystem, Optional<RackCoolingSystem> rackCoolingSystem
    ) {
        this.datacenter = Objects.requireNonNull(datacenter, "datacenter must not be null");
        this.serverTemperatures = Objects.requireNonNull(serverTemperatures, "serverTemperatures must not be null");
        this.serverOptions = Objects.requireNonNull(serverOptions, "serverOptions must not be null");
        this.roomOptions = Objects.requireNonNull(roomOptions, "roomOptions must not be null");
        this.coolingSystem = Objects.requireNonNull(coolingSystem, "coolingSystem must not be null");
        if (!serverTemperatures.uses(datacenter, serverOptions))
            throw new IllegalArgumentException("temperature state store must use the same datacenter and server options");
        this.rackCoolingSystem = Objects.requireNonNull(rackCoolingSystem, "rackCoolingSystem must not be null");
        if (rackCoolingSystem.isPresent()) {
            var roomCodes = coolingSystem.map(system -> system.configuration().units().stream()
                    .map(unit -> unit.code()).toList()).orElse(List.of());
            for (var unit : rackCoolingSystem.orElseThrow().configuration().units()) {
                if (datacenter.getRacks().stream().noneMatch(rack -> rack.getLocation().equals(unit.rackLocation())))
                    throw new IllegalArgumentException("rack cooling references unknown runtime rack: " + unit.rackLocation());
                if (roomCodes.contains(unit.code()))
                    throw new IllegalArgumentException("duplicate cooling unit code across rack and room: " + unit.code());
            }
        }
        roomTemperatureCelsius = roomOptions.initialTemperatureCelsius();
        rackAirTemperatures = initialRackAirTemperatures();
    }

    public boolean uses(Datacenter datacenter, TemperatureSystem temperatures, TemperatureSystemOptions options,
                        RoomAirTemperatureOptions roomOptions) {
        return this.datacenter == datacenter && serverTemperatures == temperatures
                && serverOptions.equals(options) && this.roomOptions.equals(roomOptions);
    }

    public boolean usesRackCooling(Optional<RackCoolingConfiguration> configuration) {
        return rackCoolingSystem.map(RackCoolingSystem::configuration).equals(configuration);
    }

    private Map<RackLocation, Double> initialRackAirTemperatures() {
        Map<RackLocation, Double> temperatures = new LinkedHashMap<>();
        rackCoolingSystem.ifPresent(system -> system.configuration().units().forEach(unit ->
                temperatures.put(unit.rackLocation(), unit.initialAirTemperatureCelsius())));
        return Map.copyOf(temperatures);
    }

    @Override
    public void update(SimulationTick tick) {
        Objects.requireNonNull(tick, "tick must not be null");
        if (lastSnapshot != null && (tick.index() <= lastSnapshot.roomAir().tickIndex()
                || tick.elapsedSeconds() <= lastSnapshot.roomAir().elapsedSeconds()))
            throw new IllegalArgumentException("coupled ticks must advance chronologically; reset before replay");
        double duration = tick.deltaSeconds();
        // A bounded tick avoids silently spending billions of iterations on malformed input.
        if (!Double.isFinite(duration) || duration <= 0.0 || duration > 86_400.0)
            throw new IllegalArgumentException("coupled tick duration must be in (0, 86400] seconds");
        int steps = (int) Math.ceil(duration);
        double dt = duration / steps;
        List<Server> servers = List.copyOf(datacenter.getServers());
        int count = servers.size();
        double[] temperatures = new double[count];
        double[] initial = new double[count];
        double[] temperatureCompensation = new double[count];
        double[] capacity = new double[count];
        double[] conductance = new double[count];
        double[] power = new double[count];
        double totalPower = 0.0;
        for (int i = 0; i < count; i++) {
            Server server = servers.get(i);
            var state = serverTemperatures.getThermalStateAt(server.getLocation());
            if (state == null) throw new IllegalStateException("missing thermal state for " + server.getLocation());
            temperatures[i] = initial[i] = state.getTemperatureCelsius();
            ServerThermalProperties properties = server.getConfig().thermalProperties();
            capacity[i] = properties == null ? serverOptions.thermalCapacityJoulesPerCelsius() : properties.thermalCapacityJoulesPerCelsius();
            conductance[i] = properties == null ? serverOptions.heatDissipationWattsPerCelsius() : properties.heatDissipationWattsPerCelsius();
            power[i] = server.getCurrentPowerWatts();
            if (!Double.isFinite(power[i]) || power[i] < 0.0)
                throw new IllegalArgumentException("server power must be finite and >= 0");
            totalPower += power[i];
        }
        // One capture of the room equipment serves the electrical ledger, the solver and the published projection.
        Optional<RoomCoolingTickCapture> roomCooling = coolingSystem.map(CoolingSystem::captureCoupledRoomCooling);
        double roomElectricalPower = roomCooling.map(RoomCoolingTickCapture::totalElectricalPowerWatts).orElse(0.0);
        requireFinite(roomElectricalPower);
        List<RoomAirCoolingPath> paths = roomCooling.map(RoomCoolingTickCapture::paths).orElse(List.of());
        List<RackCoolingUnitDefinition> rackUnits = rackCoolingSystem.map(system -> system.configuration().units()).orElse(List.of());
        int rackCount = rackUnits.size();
        double[] rackAir = new double[rackCount];
        double[] rackInitial = new double[rackCount];
        double[] rackPower = new double[rackCount];
        double[] rackRemovedByUnit = new double[rackCount];
        double[] rackExchangedByUnit = new double[rackCount];
        double[] serverHeatByRack = new double[rackCount];
        var rackEquipment = rackCoolingSystem.map(RackCoolingSystem::currentUnitSnapshots).orElse(List.of());
        List<RoomAirCoolingPath> rackPaths = new ArrayList<>();
        Map<RackLocation, Integer> rackIndex = new LinkedHashMap<>();
        for (int j = 0; j < rackCount; j++) {
            var unit = rackUnits.get(j);
            rackIndex.put(unit.rackLocation(), j);
            rackAir[j] = rackInitial[j] = rackAirTemperatures.get(unit.rackLocation());
            boolean enabled = rackEquipment.get(j).enabled();
            rackPower[j] = enabled ? unit.ratedElectricalPowerWatts() : 0.0;
            var config = rackCoolingSystem.orElseThrow().configuration();
            rackPaths.add(new RoomAirCoolingPath(enabled ? config.airDensityKilogramsPerCubicMeter()
                    * config.airSpecificHeatJoulesPerKilogramKelvin() * unit.ratedAirflowCubicMetersPerSecond() : 0.0,
                    unit.supplyAirTemperatureCelsius(), enabled ? unit.ratedCoolingCapacityWatts() : 0.0));
        }
        int[] serverRack = new int[count];
        for (int i = 0; i < count; i++) serverRack[i] = rackIndex.getOrDefault(servers.get(i).getLocation().rackLocation(), -1);
        double rackElectricalEnergy = Arrays.stream(rackPower).sum() * duration;
        double rackRemovedEnergy = 0.0;
        double rackRejectedToRoom = 0.0;
        double rackRejectedExternal = 0.0;
        double rackTransferredToRoom = 0.0;
        double room = roomTemperatureCelsius;
        double roomCompensation = 0.0;
        double transferredEnergy = 0.0;
        double removedEnergy = 0.0;
        double environmentEnergy = 0.0;
        double airCapacity = roomOptions.effectiveThermalCapacityJoulesPerCelsius();
        double environmentConductance = roomOptions.environmentHeatTransferWattsPerCelsius();
        double[] gamma = new double[count];
        double[] base = new double[count];
        for (int step = 0; step < steps; step++) {
            double coefficient = airCapacity / dt + environmentConductance;
            // Solve increments relative to the current room, avoiding cancellation of C_air * T.
            double rhs = environmentConductance * (roomOptions.environmentTemperatureCelsius() - room);
            double[] rackCoefficients = new double[rackCount];
            double[] rackRhs = new double[rackCount];
            for (int j = 0; j < rackCount; j++) {
                var unit = rackUnits.get(j);
                rackCoefficients[j] = unit.effectiveAirThermalCapacityJoulesPerCelsius() / dt + unit.roomHeatTransferWattsPerCelsius();
                rackRhs[j] = unit.effectiveAirThermalCapacityJoulesPerCelsius() / dt * (rackAir[j] - room);
            }
            for (int i = 0; i < count; i++) {
                double ratio = dt * conductance[i] / capacity[i];
                gamma[i] = ratio <= 1.0 ? conductance[i] / (1.0 + ratio)
                        : (capacity[i] / dt) / (1.0 + 1.0 / ratio);
                base[i] = temperatures[i] - room + dt * power[i] / capacity[i];
                if (serverRack[i] < 0) {
                    coefficient += gamma[i];
                    rhs += gamma[i] * base[i];
                } else {
                    rackCoefficients[serverRack[i]] += gamma[i];
                    rackRhs[serverRack[i]] += gamma[i] * base[i];
                }
            }
            requireFinite(coefficient);
            requireFinite(rhs);
            List<CoupledRackAirSolver.RackEquation> rackEquations = new ArrayList<>();
            for (int j = 0; j < rackCount; j++) {
                requireFinite(rackCoefficients[j]);
                requireFinite(rackRhs[j]);
                rackEquations.add(new CoupledRackAirSolver.RackEquation(rackCoefficients[j], rackRhs[j],
                        rackUnits.get(j).roomHeatTransferWattsPerCelsius(), rackPaths.get(j), rackPower[j],
                        rackUnits.get(j).heatRejectionDestination() == HeatRejectionDestination.ROOM));
            }
            double roomIncrement = CoupledRackAirSolver.solveOffset(coefficient, rhs / coefficient, room, paths, rackEquations);
            // Compensate substep additions so small changes are not lost when storing absolute temperatures.
            double correctedRoomIncrement = roomIncrement - roomCompensation;
            double nextRoom = room + correctedRoomIncrement;
            roomCompensation = (nextRoom - room) - correctedRoomIncrement;
            double[] rackOffsets = new double[rackCount];
            for (int j = 0; j < rackCount; j++) {
                var equation = rackEquations.get(j);
                rackOffsets[j] = equation.temperatureOffsetAt(roomIncrement, room);
                rackAir[j] = room + rackOffsets[j];
                double removed = rackPaths.get(j).removedHeatWatts(rackAir[j]);
                rackRemovedEnergy += removed * dt;
                rackRemovedByUnit[j] += removed * dt;
                double rejected = (removed + rackPower[j]) * dt;
                if (equation.rejectsToRoom()) rackRejectedToRoom += rejected;
                else rackRejectedExternal += rejected;
                double exchanged = equation.roomConductance() * (rackOffsets[j] - roomIncrement) * dt;
                rackTransferredToRoom += exchanged;
                rackExchangedByUnit[j] += exchanged;
            }
            for (int i = 0; i < count; i++) {
                double reference = serverRack[i] < 0 ? roomIncrement : rackOffsets[serverRack[i]];
                double transfer = gamma[i] * (base[i] - reference);
                double increment = dt * (power[i] - transfer) / capacity[i] - temperatureCompensation[i];
                double nextTemperature = temperatures[i] + increment;
                temperatureCompensation[i] = (nextTemperature - temperatures[i]) - increment;
                temperatures[i] = nextTemperature;
                requireFinite(temperatures[i]);
                transferredEnergy += transfer * dt;
                if (serverRack[i] >= 0) serverHeatByRack[serverRack[i]] += transfer * dt;
            }
            removedEnergy += paths.stream().mapToDouble(path -> path.removedHeatWatts(nextRoom)).sum() * dt;
            environmentEnergy += environmentConductance
                    * (nextRoom - roomOptions.environmentTemperatureCelsius()) * dt;
            room = nextRoom;
        }
        double serverEnergyChange = 0.0;
        for (int i = 0; i < count; i++) serverEnergyChange += capacity[i] * (temperatures[i] - initial[i]);
        double rackAirEnergyChange = 0.0;
        Map<RackLocation, Double> nextRackAir = new LinkedHashMap<>();
        for (int j = 0; j < rackCount; j++) {
            var unit = rackUnits.get(j);
            rackAirEnergyChange += unit.effectiveAirThermalCapacityJoulesPerCelsius() * (rackAir[j] - rackInitial[j]);
            nextRackAir.put(unit.rackLocation(), rackAir[j]);
        }
        Map<RackLocation, Double> nextRackAirSnapshot = Map.copyOf(nextRackAir);
        List<RackCoolingUnitThermalSnapshot> rackUnitCaptures = new ArrayList<>();
        for (int j = 0; j < rackCount; j++) {
            var unit = rackUnits.get(j);
            double electricity = rackPower[j] * duration;
            rackUnitCaptures.add(new RackCoolingUnitThermalSnapshot(rackEquipment.get(j), unit.rackLocation(),
                    unit.heatRejectionDestination(), rackAir[j], rackPaths.get(j).removedHeatWatts(rackAir[j]),
                    unit.roomHeatTransferWattsPerCelsius() * (rackAir[j] - room), electricity,
                    rackRemovedByUnit[j], rackRemovedByUnit[j] + electricity,
                    unit.effectiveAirThermalCapacityJoulesPerCelsius() * (rackAir[j] - rackInitial[j]),
                    serverHeatByRack[j], rackExchangedByUnit[j]));
        }
        Optional<RackCoolingSnapshot> rackCapture = rackCount == 0 ? Optional.empty()
                : Optional.of(new RackCoolingSnapshot(tick.index(), tick.elapsedSeconds(), rackUnitCaptures));
        double nextItEnergyWh = consumedItEnergyWh + totalPower * duration / 3600;
        double nextRoomEnergyWh = consumedRoomCoolingEnergyWh + roomElectricalPower * duration / 3600;
        double nextRackEnergyWh = consumedRackCoolingEnergyWh + rackElectricalEnergy / 3600;
        requireFinite(nextItEnergyWh);
        requireFinite(nextRoomEnergyWh);
        requireFinite(nextRackEnergyWh);
        Optional<FacilityEnergySnapshot> facilityCapture = coolingSystem.isEmpty() && rackCoolingSystem.isEmpty()
                ? Optional.empty() : Optional.of(new FacilityEnergySnapshot(tick.index(), tick.elapsedSeconds(),
                nextItEnergyWh, nextRoomEnergyWh, nextRackEnergyWh, totalPower, roomElectricalPower,
                Arrays.stream(rackPower).sum()));
        CoupledRoomThermalSnapshot snapshot = new CoupledRoomThermalSnapshot(
                new RoomAirTemperatureSnapshot(tick.index(), tick.elapsedSeconds(), room),
                totalPower * duration, serverEnergyChange, airCapacity * (room - roomTemperatureCelsius),
                transferredEnergy, removedEnergy, environmentEnergy, rackAirEnergyChange,
                rackElectricalEnergy, rackRemovedEnergy, rackRejectedToRoom, rackRejectedExternal, rackTransferredToRoom,
                rackCapture, facilityCapture);
        if (rackCount > 0) {
            double energyScale = Math.abs(snapshot.inputElectricalEnergyJoules())
                    + Math.abs(snapshot.rackCoolingElectricalEnergyJoules())
                    + Math.abs(snapshot.serverEnergyChangeJoules()) + Math.abs(snapshot.roomAirEnergyChangeJoules())
                    + Math.abs(snapshot.rackAirEnergyChangeJoules()) + Math.abs(snapshot.removedHeatJoules())
                    + Math.abs(snapshot.rackHeatRejectedExternalJoules()) + Math.abs(snapshot.environmentHeatLossJoules());
            requireFinite(energyScale);
            if (Math.abs(snapshot.energyBalanceResidualJoules()) > 1e-6 + 1e-9 * energyScale)
                throw new IllegalArgumentException("coupled rack energy balance exceeds numerical tolerance: tick=" + tick.index()
                        + ", residual=" + snapshot.energyBalanceResidualJoules() + ", tolerance=" + (1e-6 + 1e-9 * energyScale));
        }
        final double finalRoom = room;
        CoolingSnapshot coolingSnapshot = coolingSystem.map(system -> system.snapshotForMixedRoom(
                roomCooling.orElseThrow(), new CoolingTickInput(tick.index(), duration, capturedHeatLoads(servers, power)),
                finalRoom)).orElse(null);
        // Publish only after every calculation and snapshot validation succeeds.
        for (int i = 0; i < count; i++) serverTemperatures.setTemperatureCelsiusAt(servers.get(i).getLocation(), temperatures[i]);
        roomTemperatureCelsius = room;
        rackAirTemperatures = nextRackAirSnapshot;
        consumedItEnergyWh = nextItEnergyWh;
        consumedRoomCoolingEnergyWh = nextRoomEnergyWh;
        consumedRackCoolingEnergyWh = nextRackEnergyWh;
        lastSnapshot = snapshot;
        lastCoolingSnapshot = coolingSnapshot;
    }

    private static void requireFinite(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("coupled thermal calculation must remain finite");
    }

    /** Zone loads come from the powers captured at the start of the tick, never from a second live read. */
    private static List<ServerHeatLoad> capturedHeatLoads(List<Server> servers, double[] powerWatts) {
        List<ServerHeatLoad> heatLoads = new ArrayList<>(servers.size());
        for (int i = 0; i < servers.size(); i++)
            heatLoads.add(new ServerHeatLoad(servers.get(i).getLocation(), powerWatts[i]));
        return heatLoads;
    }

    /** Read-only local air temperatures; no fallback to server or room averages. */
    public Map<RackLocation, Double> rackAirTemperaturesCelsius() {
        return rackAirTemperatures;
    }

    public OptionalDouble rackAirTemperatureCelsius(RackLocation rack) {
        Objects.requireNonNull(rack, "rack must not be null");
        Double temperature = rackAirTemperatures.get(rack);
        return temperature == null ? OptionalDouble.empty() : OptionalDouble.of(temperature);
    }

    /** The same authoritative controls consumed by the thermal update. */
    public Optional<RackCoolingSystem> rackCoolingSystem() {
        return rackCoolingSystem;
    }

    public double roomAirTemperatureCelsius() {
        return roomTemperatureCelsius;
    }

    public Optional<CoupledRoomThermalSnapshot> lastSnapshot() {
        return Optional.ofNullable(lastSnapshot);
    }

    public Optional<RackCoolingSnapshot> lastRackCoolingSnapshot() {
        return lastSnapshot == null ? Optional.empty() : lastSnapshot.rackCoolingSnapshot();
    }

    public Optional<FacilityEnergySnapshot> lastFacilityEnergySnapshot() {
        return lastSnapshot == null ? Optional.empty() : lastSnapshot.facilityEnergySnapshot();
    }

    public Optional<CoolingSnapshot> lastCoolingSnapshot() {
        return Optional.ofNullable(lastCoolingSnapshot);
    }

    @Override
    public void reset() {
        for (Server server : datacenter.getServers())
            serverTemperatures.setTemperatureCelsiusAt(server.getLocation(), serverOptions.defaultInitialTemperatureCelsius());
        roomTemperatureCelsius = roomOptions.initialTemperatureCelsius();
        consumedItEnergyWh = 0;
        consumedRoomCoolingEnergyWh = 0;
        consumedRackCoolingEnergyWh = 0;
        lastSnapshot = null;
        lastCoolingSnapshot = null;
        coolingSystem.ifPresent(CoolingSystem::reset);
        rackCoolingSystem.ifPresent(RackCoolingSystem::reset);
        rackAirTemperatures = initialRackAirTemperatures();
    }
}

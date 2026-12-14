package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.temperature.ServerThermalState;
import com.cpz.sim.foundation.engine.Simulatable;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Engine that records which observable state each registered system changes during a tick.
 *
 * <p>The probe is a drop-in {@link SimulationEngine}: the composition registers its systems exactly
 * as a consumer would, and every registration is wrapped so the probe reads the shared model state
 * immediately before and after that system runs.</p>
 *
 * <p>Stages are described by <em>what they changed</em>, never by their class, so the traces stay
 * meaningful when the composition is reshaped. Type names are kept for diagnostics only and are
 * never asserted. This mirrors the contract of the UI characterization probe of F05a, which is why
 * the recorded sequences are directly comparable with it.</p>
 *
 * @author CPZ
 */
final class CompositionStageProbe extends SimulationEngine {

    /** Observable effects of one registered position during one tick. */
    record StageEffects(
            int position,
            boolean thermalProtection,
            boolean utilization,
            boolean power,
            boolean serverTemperature,
            boolean hardwareStatus,
            boolean coolingCapture,
            boolean accumulatedEnergy
    ) {

        /** Returns the canonical label of this stage, or {@code none} when it changed nothing. */
        String label() {
            List<String> changes = new ArrayList<>();
            if (thermalProtection) changes.add("protection");
            if (utilization) changes.add("utilization");
            if (power) changes.add("power");
            if (serverTemperature) changes.add("temperature");
            if (hardwareStatus) changes.add("status");
            if (coolingCapture) changes.add("cooling");
            if (accumulatedEnergy) changes.add("energy");
            return changes.isEmpty() ? "none" : String.join("+", changes);
        }

        /** Indicates that this stage published authoritative input for the tick. */
        boolean input() {
            return utilization || power;
        }
    }

    private record ModelState(
            Map<ServerLocation, ThermalProtectionState> thermalProtection,
            Map<ServerLocation, Double> utilization,
            Map<ServerLocation, Double> power,
            Map<ServerLocation, Double> temperature,
            Map<ServerLocation, HardwareStatus> status
    ) {
    }

    private final Datacenter datacenter;
    private TemperatureSystem temperatures;
    private final List<String> registeredTypeNames = new ArrayList<>();
    private final List<StageEffects> effects = new ArrayList<>();
    private final List<Integer> resetOrder = new ArrayList<>();
    private Supplier<Optional<CoolingSnapshot>> coolingCapture = Optional::empty;
    private DoubleSupplier accumulatedEnergyWh = () -> 0.0;

    CompositionStageProbe(SimulationClock clock, Datacenter datacenter) {
        super(clock);
        this.datacenter = Objects.requireNonNull(datacenter, "datacenter must not be null");
    }

    /**
     * Observes the per-server thermal state store the composition created.
     *
     * <p>Bound after construction because the composition owns that store and is itself built
     * while registering on this engine. No system has run at that point.</p>
     */
    void observeTemperatures(TemperatureSystem store) {
        temperatures = Objects.requireNonNull(store, "store must not be null");
    }

    /**
     * Observes the cooling capture the composition publishes.
     *
     * <p>Bound after construction because the composition is built while registering on this
     * engine and only then exposes its capture.</p>
     */
    void observeCoolingCapture(Supplier<Optional<CoolingSnapshot>> supplier) {
        coolingCapture = Objects.requireNonNull(supplier, "supplier must not be null");
    }

    /** Observes the accumulated electrical energy ledger of the composition. */
    void observeAccumulatedEnergy(DoubleSupplier supplier) {
        accumulatedEnergyWh = Objects.requireNonNull(supplier, "supplier must not be null");
    }

    @Override
    public void register(Simulatable system) {
        Objects.requireNonNull(system, "system must not be null");
        int position = registeredTypeNames.size();
        registeredTypeNames.add(system.getClass().getSimpleName());
        super.register(new Simulatable() {

            @Override
            public void update(SimulationTick tick) {
                ModelState before = capture();
                CoolingSnapshot coolingBefore = coolingCapture.get().orElse(null);
                double energyBefore = accumulatedEnergyWh.getAsDouble();
                system.update(tick);
                ModelState after = capture();
                effects.add(new StageEffects(
                        position,
                        !before.thermalProtection().equals(after.thermalProtection()),
                        !before.utilization().equals(after.utilization()),
                        !before.power().equals(after.power()),
                        !before.temperature().equals(after.temperature()),
                        !before.status().equals(after.status()),
                        coolingBefore != coolingCapture.get().orElse(null),
                        energyBefore != accumulatedEnergyWh.getAsDouble()
                ));
            }

            @Override
            public void reset() {
                resetOrder.add(position);
                system.reset();
            }
        });
    }

    @Override
    public SimulationTick step() {
        if (temperatures == null) throw new IllegalStateException("observeTemperatures must be bound before stepping");
        effects.clear();
        return super.step();
    }

    @Override
    public void reset() {
        effects.clear();
        resetOrder.clear();
        super.reset();
    }

    /** Returns the effects of every registered position during the last completed tick. */
    List<StageEffects> lastTickEffects() {
        return List.copyOf(effects);
    }

    /** Returns the canonical stage labels of the last completed tick, in execution order. */
    List<String> lastTickStages() {
        return effects.stream().map(StageEffects::label).toList();
    }

    /** Returns the registered positions visited by the last {@link #reset()}, in execution order. */
    List<Integer> lastResetOrder() {
        return List.copyOf(resetOrder);
    }

    /** Returns the simple type names of the registered systems, for diagnostics only. */
    List<String> registeredTypeNames() {
        return List.copyOf(registeredTypeNames);
    }

    /** Returns the only position matching the predicate, failing when it is not unique. */
    int singlePositionWhere(Predicate<StageEffects> predicate, String description) {
        List<StageEffects> matches = effects.stream().filter(predicate).toList();
        if (matches.size() != 1)
            throw new AssertionError("expected exactly one stage that " + description + " but found "
                    + matches.size() + " in " + lastTickStages());
        return matches.getFirst().position();
    }

    private ModelState capture() {
        Map<ServerLocation, ThermalProtectionState> thermalProtection = new LinkedHashMap<>();
        Map<ServerLocation, Double> utilization = new LinkedHashMap<>();
        Map<ServerLocation, Double> power = new LinkedHashMap<>();
        Map<ServerLocation, Double> temperature = new LinkedHashMap<>();
        Map<ServerLocation, HardwareStatus> status = new LinkedHashMap<>();
        for (Server server : datacenter.getServers()) {
            ServerLocation location = server.getLocation();
            thermalProtection.put(location, server.getThermalProtectionState());
            utilization.put(location, server.getUtilization());
            power.put(location, (double) server.getCurrentPowerWatts());
            status.put(location, server.getStatus());
            ServerThermalState state = temperatures.getThermalStateAt(location);
            temperature.put(location, state == null ? Double.NaN : state.getTemperatureCelsius());
        }
        return new ModelState(thermalProtection, utilization, power, temperature, status);
    }
}

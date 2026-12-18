package com.cpz.sim.datacenter.history;

import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Captures and stores complete historical snapshots after simulation steps.
 *
 * <p>Call {@link #record(SimulationTick)} after all simulation systems for the
 * tick have run. The recorder does not advance the simulation engine.</p>
 *
 * <p>Building the step snapshot belongs to
 * {@link DatacenterSimulationStepSnapshotProvider}, which this recorder owns and which knows
 * nothing about histories. What remains here is the writing: feeding the hot-aisle history and
 * appending the captured step to the destination history, in that order and only once the capture
 * is complete.</p>
 *
 * @author CPZ
 */
public final class DatacenterSimulationHistoryRecorder {

    private final DatacenterSimulationStepSnapshotProvider stepSnapshotProvider;
    private final DatacenterSimulationHistory history;
    private final Optional<HotAisleTemperatureHistoryRecorder> hotAisleTemperatureHistoryRecorder;

    /**
     * Creates a history recorder without cooling snapshots.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     */
    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider
    ) {
        this(
                energySnapshotProvider,
                temperatureSnapshotProvider,
                healthSnapshotProvider,
                operationalSnapshotProvider,
                Optional::empty,
                new DatacenterSimulationHistory(),
                Optional.empty()
        );
    }

    /**
     * Creates a history recorder.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param coolingSnapshotSupplier latest cooling snapshot supplier
     */
    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier
    ) {
        this(
                energySnapshotProvider,
                temperatureSnapshotProvider,
                healthSnapshotProvider,
                operationalSnapshotProvider,
                coolingSnapshotSupplier,
                new DatacenterSimulationHistory(),
                Optional.empty()
        );
    }

    /**
     * Creates a history recorder without cooling snapshots that also records
     * the hot-aisle temperature history.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param hotAisleTemperatureHistoryRecorder hot-aisle temperature recorder
     */
    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            HotAisleTemperatureHistoryRecorder hotAisleTemperatureHistoryRecorder
    ) {
        this(
                energySnapshotProvider,
                temperatureSnapshotProvider,
                healthSnapshotProvider,
                operationalSnapshotProvider,
                Optional::empty,
                new DatacenterSimulationHistory(),
                hotAisleTemperatureHistoryRecorder
        );
    }

    /**
     * Creates a history recorder using an existing history instance.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param coolingSnapshotSupplier latest cooling snapshot supplier
     * @param history destination history
     */
    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            DatacenterSimulationHistory history
    ) {
        this(
                energySnapshotProvider,
                temperatureSnapshotProvider,
                healthSnapshotProvider,
                operationalSnapshotProvider,
                coolingSnapshotSupplier,
                history,
                Optional.empty()
        );
    }

    /**
     * Creates a history recorder that also maintains the hot-aisle
     * temperature history after every captured operational snapshot.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param coolingSnapshotSupplier latest cooling snapshot supplier
     * @param history destination complete-step history
     * @param hotAisleTemperatureHistoryRecorder hot-aisle temperature recorder
     */
    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            DatacenterSimulationHistory history,
            HotAisleTemperatureHistoryRecorder hotAisleTemperatureHistoryRecorder
    ) {
        this(
                energySnapshotProvider,
                temperatureSnapshotProvider,
                healthSnapshotProvider,
                operationalSnapshotProvider,
                coolingSnapshotSupplier,
                history,
                Optional.of(Objects.requireNonNull(hotAisleTemperatureHistoryRecorder, "hotAisleTemperatureHistoryRecorder must not be null"))
        );
    }

    private DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            DatacenterSimulationHistory history,
            Optional<HotAisleTemperatureHistoryRecorder> hotAisleTemperatureHistoryRecorder
    ) {
        this(energySnapshotProvider, temperatureSnapshotProvider, healthSnapshotProvider, operationalSnapshotProvider,
                coolingSnapshotSupplier, history, hotAisleTemperatureHistoryRecorder, Optional::empty);
    }

    public DatacenterSimulationHistoryRecorder(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            DatacenterSimulationHistory history,
            Optional<HotAisleTemperatureHistoryRecorder> hotAisleTemperatureHistoryRecorder,
            Supplier<Optional<CoupledRoomThermalSnapshot>> coupledThermalSnapshotSupplier
    ) {
        this.stepSnapshotProvider = new DatacenterSimulationStepSnapshotProvider(energySnapshotProvider,
                temperatureSnapshotProvider, healthSnapshotProvider, operationalSnapshotProvider,
                coolingSnapshotSupplier, coupledThermalSnapshotSupplier);
        this.history = Objects.requireNonNull(history, "history must not be null");
        this.hotAisleTemperatureHistoryRecorder = Objects.requireNonNull(hotAisleTemperatureHistoryRecorder, "hotAisleTemperatureHistoryRecorder must not be null");
    }

    /**
     * Captures and records a completed simulation tick.
     *
     * <p>Nothing is written until the capture is complete, so a capture that fails leaves both
     * histories exactly as they were. Once it succeeds the hot-aisle history is fed first and the
     * step history second; a failing write is propagated and whatever was already written stays
     * written, as this recorder performs no rollback.</p>
     *
     * @param tick completed simulation tick
     * @return recorded step snapshot
     */
    public DatacenterSimulationStepSnapshot record(SimulationTick tick) {
        DatacenterSimulationStepSnapshotProvider.Capture capture = stepSnapshotProvider.capture(tick);
        DatacenterSimulationStepSnapshot stepSnapshot = capture.stepSnapshot();
        hotAisleTemperatureHistoryRecorder.ifPresent(recorder -> recorder.record(capture.operationalSnapshot()));
        history.record(stepSnapshot);
        return stepSnapshot;
    }

    /**
     * Returns a step capture bound to one simulation, which records nothing anywhere.
     *
     * <p>This is the only way to reach the capture from outside this package. A consumer that wants
     * to look at a finished step, and not to accumulate a series, builds one of these instead of a
     * recorder: the returned function owns no history, creates none, consults none and writes to
     * none. It never advances the simulation, never re-reads an input source and never touches the
     * physical state, so capturing the same completed tick twice over the same state yields
     * equivalent values.</p>
     *
     * <p>The function is bound once and keeps nothing between calls: the two suppliers are read on
     * every capture, so each snapshot reflects the captures the simulation has published at that
     * moment. Nothing is cached, so a consumer that wants to retain a step must keep the returned
     * snapshot, which is immutable and stays valid however far the simulation advances afterwards.
     * The arguments are checked when the function is built, not on the first capture, and in the
     * same order and with the same messages a recorder checks them.</p>
     *
     * <p>The caller decides which tick to capture, and must pass one its simulation has actually
     * completed: the capture reads live model state and labels it with the tick it is given, so a
     * tick that never completed, or one that is no longer the current state, produces a snapshot
     * that misrepresents it. This signature knows nothing about rooms, sessions or sites; pairing a
     * capture with an identity is the caller's business.</p>
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param coolingSnapshotSupplier latest cooling snapshot supplier
     * @param coupledThermalSnapshotSupplier latest coupled room thermal snapshot supplier
     * @return a function that captures the complete snapshot of the tick it is given
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    public static Function<SimulationTick, DatacenterSimulationStepSnapshot> stepSnapshotCapture(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            Supplier<Optional<CoupledRoomThermalSnapshot>> coupledThermalSnapshotSupplier
    ) {
        DatacenterSimulationStepSnapshotProvider stepSnapshotProvider =
                new DatacenterSimulationStepSnapshotProvider(energySnapshotProvider, temperatureSnapshotProvider,
                        healthSnapshotProvider, operationalSnapshotProvider, coolingSnapshotSupplier,
                        coupledThermalSnapshotSupplier);
        return tick -> stepSnapshotProvider.capture(tick).stepSnapshot();
    }

    /**
     * Returns the destination history.
     *
     * @return simulation history
     */
    public DatacenterSimulationHistory history() {
        return history;
    }

    /**
     * Returns the hot-aisle history when this recorder was configured
     * to capture it.
     *
     * @return attached hot-aisle temperature history, if any
     */
    public Optional<HotAisleTemperatureHistory> hotAisleTemperatureHistory() {
        return hotAisleTemperatureHistoryRecorder.map(HotAisleTemperatureHistoryRecorder::history);
    }

    /**
     * Clears the destination history.
     */
    public void clear() {
        history.clear();
        hotAisleTemperatureHistoryRecorder.ifPresent(HotAisleTemperatureHistoryRecorder::clear);
    }
}

package com.cpz.sim.datacenter.history;

import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshot;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshot;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Builds the complete snapshot of one finished simulation step, and nothing else.
 *
 * <p>This is the single implementation of the capture that
 * {@link DatacenterSimulationHistoryRecorder} used to carry inline. Capturing creates no history,
 * consults none, writes to none, and never advances the simulation: it only reads the providers and
 * the captures the consumer supplies, once each, and assembles them. A caller that only wants to
 * look at the current step therefore has no reason to build a recorder.</p>
 *
 * <h2>Reading order</h2>
 * <p>The tick is validated before any provider is reached, and the five sources are then read once
 * each, in this order: energy, temperature, health, room cooling and coupled room thermal. Order
 * matters because the providers read live model state, so a stage that mutated the model between
 * two reads would be captured by the later one only. Nothing is cached between captures: two
 * captures of the same tick read everything again, which is what makes a capture always reflect the
 * state at the moment it is taken.</p>
 *
 * <p>Both suppliers must return a non-null {@link Optional}. An empty {@code Optional} is a valid
 * answer and states that the simulation published no such capture; {@code null} is a programming
 * error and is rejected as one.</p>
 *
 * <h2>Reuse outside this package</h2>
 * <p>This class is package-private on purpose: MS05a adds no public API. Java has no visibility
 * between sibling packages, so {@code com.cpz.sim.datacenter.factory}, where
 * {@code RoomSimulationSession} lives, cannot reach it as it stands. When a room session has to
 * capture its own step, one of these two bridges is enough and neither is built yet:</p>
 * <ul>
 *   <li>promote this class, or a narrow interface it implements, to public in this package, which
 *       widens the published API by exactly one capture entry point; or</li>
 *   <li>keep it package-private and let {@code history} expose a public factory that hands the
 *       session a {@code Function<SimulationTick, DatacenterSimulationStepSnapshot>}, which widens
 *       the API by one method and keeps the type itself internal.</li>
 * </ul>
 * <p>Until then the only consumers are this package and its tests, which share the package and so
 * can exercise a capture with no history attached.</p>
 *
 * @author CPZ
 */
final class DatacenterSimulationStepSnapshotProvider {

    /**
     * One captured step together with the operational view it was assembled from.
     *
     * <p>{@link DatacenterSimulationStepSnapshot} may hold a different operational instance than
     * the one the provider produced, because its constructor attaches the room cooling capture to
     * operational views built without it. The hot-aisle history is fed from the provider's own
     * instance, so the capture returns it instead of letting the writer pick one.</p>
     *
     * @param stepSnapshot complete snapshot of the finished step
     * @param operationalSnapshot operational view as {@link DatacenterOperationalSnapshotProvider}
     *                            produced it for this capture
     */
    record Capture(
            DatacenterSimulationStepSnapshot stepSnapshot,
            DatacenterOperationalSnapshot operationalSnapshot
    ) {

        Capture {
            Objects.requireNonNull(stepSnapshot, "stepSnapshot must not be null");
            Objects.requireNonNull(operationalSnapshot, "operationalSnapshot must not be null");
        }
    }

    private final EnergyConsumptionSnapshotProvider energySnapshotProvider;
    private final TemperatureSnapshotProvider temperatureSnapshotProvider;
    private final HealthSnapshotProvider healthSnapshotProvider;
    private final DatacenterOperationalSnapshotProvider operationalSnapshotProvider;
    private final Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier;
    private final Supplier<Optional<CoupledRoomThermalSnapshot>> coupledThermalSnapshotSupplier;

    /**
     * Binds the capture to the providers and captures of one simulation.
     *
     * @param energySnapshotProvider energy snapshot provider
     * @param temperatureSnapshotProvider temperature snapshot provider
     * @param healthSnapshotProvider health snapshot provider
     * @param operationalSnapshotProvider operational snapshot provider
     * @param coolingSnapshotSupplier latest cooling snapshot supplier
     * @param coupledThermalSnapshotSupplier latest coupled room thermal snapshot supplier
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    DatacenterSimulationStepSnapshotProvider(
            EnergyConsumptionSnapshotProvider energySnapshotProvider,
            TemperatureSnapshotProvider temperatureSnapshotProvider,
            HealthSnapshotProvider healthSnapshotProvider,
            DatacenterOperationalSnapshotProvider operationalSnapshotProvider,
            Supplier<Optional<CoolingSnapshot>> coolingSnapshotSupplier,
            Supplier<Optional<CoupledRoomThermalSnapshot>> coupledThermalSnapshotSupplier
    ) {
        this.coupledThermalSnapshotSupplier = Objects.requireNonNull(coupledThermalSnapshotSupplier,
                "coupledThermalSnapshotSupplier must not be null");
        this.energySnapshotProvider = Objects.requireNonNull(energySnapshotProvider, "energySnapshotProvider must not be null");
        this.temperatureSnapshotProvider = Objects.requireNonNull(temperatureSnapshotProvider, "temperatureSnapshotProvider must not be null");
        this.healthSnapshotProvider = Objects.requireNonNull(healthSnapshotProvider, "healthSnapshotProvider must not be null");
        this.operationalSnapshotProvider = Objects.requireNonNull(operationalSnapshotProvider, "operationalSnapshotProvider must not be null");
        this.coolingSnapshotSupplier = Objects.requireNonNull(coolingSnapshotSupplier, "coolingSnapshotSupplier must not be null");
    }

    /**
     * Captures a completed simulation tick without recording it anywhere.
     *
     * @param tick completed simulation tick
     * @return the captured step and the operational view it was assembled from
     *
     * @throws NullPointerException if {@code tick} is {@code null} or if a supplier returns
     *                              {@code null}
     * @throws RuntimeException propagated unchanged from a provider, a supplier or a snapshot
     *                          validation; the capture then yields nothing at all
     */
    Capture capture(SimulationTick tick) {
        Objects.requireNonNull(tick, "tick must not be null");
        EnergyConsumptionSnapshot energySnapshot = energySnapshotProvider.snapshot(tick);
        TemperatureSnapshot temperatureSnapshot = temperatureSnapshotProvider.snapshot(tick);
        HealthSnapshot healthSnapshot = healthSnapshotProvider.snapshot(tick);
        Optional<CoolingSnapshot> coolingSnapshot =
                Objects.requireNonNull(coolingSnapshotSupplier.get(), "coolingSnapshotSupplier must not return null");
        Optional<CoupledRoomThermalSnapshot> thermal = Objects.requireNonNull(coupledThermalSnapshotSupplier.get(),
                "coupledThermalSnapshotSupplier must not return null");
        DatacenterOperationalSnapshot operationalSnapshot = operationalSnapshotProvider.snapshot(
                energySnapshot, temperatureSnapshot, healthSnapshot, coolingSnapshot,
                thermal.map(CoupledRoomThermalSnapshot::roomAir),
                thermal.flatMap(CoupledRoomThermalSnapshot::rackCoolingSnapshot),
                thermal.flatMap(CoupledRoomThermalSnapshot::facilityEnergySnapshot));
        DatacenterSimulationStepSnapshot stepSnapshot =
                new DatacenterSimulationStepSnapshot(
                        energySnapshot,
                        temperatureSnapshot,
                        healthSnapshot,
                        coolingSnapshot,
                        operationalSnapshot,
                        thermal
                );
        return new Capture(stepSnapshot, operationalSnapshot);
    }
}

package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.temperature.RoomAirCoolingPath;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Immutable view of the room cooling equipment taken once per coupled tick.
 *
 * <p>The capture freezes the operational unit states, the per-zone resources,
 * the recirculation fraction and the cold-air paths derived from them. The same
 * instance feeds the electrical ledger, the air solver and the published
 * projection, so a command issued after the capture cannot change part of a
 * tick while leaving the rest untouched.</p>
 *
 * <p>Zones keep their configuration order and every path keeps the zone it was
 * derived from, so {@link #paths()} is the concatenation of the per-zone lists
 * in that same order.</p>
 *
 * @param unitSnapshots operational unit states in configuration order
 * @param totalElectricalPowerWatts electrical power of the captured units
 * @param zones per-zone resources, recirculation and paths in configuration
 *        order
 * @param paths every captured cold-air path, grouped by zone
 *
 * @author CPZ
 */
record RoomCoolingTickCapture(
        List<CoolingUnitSnapshot> unitSnapshots,
        double totalElectricalPowerWatts,
        List<Zone> zones,
        List<RoomAirCoolingPath> paths
) {

    /**
     * Creates a room cooling capture.
     *
     * @throws NullPointerException if a collection or one of its elements is
     *         {@code null}
     */
    RoomCoolingTickCapture {
        unitSnapshots = List.copyOf(Objects.requireNonNull(unitSnapshots, "unitSnapshots must not be null"));
        zones = List.copyOf(Objects.requireNonNull(zones, "zones must not be null"));
        paths = List.copyOf(Objects.requireNonNull(paths, "paths must not be null"));
    }

    /**
     * Captures the given units and zones, deriving the flattened path list and
     * the total electrical power from them.
     *
     * @param unitSnapshots operational unit states in configuration order
     * @param zones per-zone captures in configuration order
     * @return immutable capture for one tick
     */
    static RoomCoolingTickCapture of(List<CoolingUnitSnapshot> unitSnapshots, List<Zone> zones) {
        Objects.requireNonNull(unitSnapshots, "unitSnapshots must not be null");
        Objects.requireNonNull(zones, "zones must not be null");
        List<RoomAirCoolingPath> paths = new ArrayList<>();
        for (Zone zone : zones) paths.addAll(zone.paths());
        double totalElectricalPowerWatts = unitSnapshots.stream()
                .mapToDouble(unit -> unit.currentElectricalPowerWatts()).sum();
        return new RoomCoolingTickCapture(unitSnapshots, totalElectricalPowerWatts, zones, paths);
    }

    /**
     * Resources, recirculation and cold-air paths captured for one cooling zone.
     *
     * @param zoneCode cooling-zone code
     * @param supplyAirflowCubicMetersPerSecond supply airflow reaching the zone
     * @param exhaustAirflowCubicMetersPerSecond extraction airflow affecting the
     *        zone
     * @param availableCoolingCapacityWatts cooling capacity available to the
     *        zone
     * @param recirculationFraction balance-based recirculation target of the
     *        zone
     * @param paths cold-air paths of the zone in configuration order
     */
    record Zone(
            String zoneCode,
            double supplyAirflowCubicMetersPerSecond,
            double exhaustAirflowCubicMetersPerSecond,
            double availableCoolingCapacityWatts,
            double recirculationFraction,
            List<RoomAirCoolingPath> paths
    ) {

        /**
         * Creates a zone capture.
         *
         * @throws NullPointerException if {@code zoneCode}, {@code paths} or one
         *         of its elements is {@code null}
         */
        Zone {
            Objects.requireNonNull(zoneCode, "zoneCode must not be null");
            paths = List.copyOf(Objects.requireNonNull(paths, "paths must not be null"));
        }

        /**
         * Returns the instantaneous removal of the captured paths at the given
         * air temperature.
         *
         * <p>This is a power in watts at a single temperature. The energy of a
         * tick is integrated over the solver substeps and is never this value
         * multiplied by the tick duration.</p>
         *
         * @param temperatureCelsius mixed-room air temperature
         * @return removed heat in watts
         */
        double removedHeatWatts(double temperatureCelsius) {
            double removedHeatWatts = 0.0;
            for (RoomAirCoolingPath path : paths) removedHeatWatts += path.removedHeatWatts(temperatureCelsius);
            return removedHeatWatts;
        }
    }
}

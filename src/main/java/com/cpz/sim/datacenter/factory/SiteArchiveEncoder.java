package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RoomAirTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Turns one room capture into the rows of one tick, for every section of the archive.
 *
 * <p>This is the one place that knows which field of which capture becomes which column. It
 * reduces nothing, averages nothing and drops nothing: every figure written here is a figure the
 * capture published, and the ones the capture does not have are written as the absence they are.
 *
 * <h2>Order</h2>
 * <p>Rows are written in an order that does not depend on how a map happened to iterate. Racks go
 * by column then rack code, servers by their full location code, cooling units room-first then
 * rack, each sorted by unit code, and zones in the order the capture lists them, which is the
 * order the room model built them in. Two runs of the same scenario therefore produce the same
 * file, byte for byte, which is what makes an idempotent retry possible at all.
 *
 * @see SiteArchiveSchema
 */
final class SiteArchiveEncoder {

    private SiteArchiveEncoder() {
        throw new AssertionError("SiteArchiveEncoder is a stateless encoder and is not instantiable");
    }

    /**
     * Appends every row of one tick to the rows gathered so far.
     *
     * @param rows the rows of the open period, by section
     * @param tick the confirmed tick
     * @param step the capture of that tick for one room
     */
    static void append(Map<SiteArchiveSchema.Section, List<List<String>>> rows, SimulationTick tick,
            DatacenterSimulationStepSnapshot step) {
        Objects.requireNonNull(rows, "rows cannot be null");
        Objects.requireNonNull(tick, "tick cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        rows.computeIfAbsent(SiteArchiveSchema.Section.ROOM_TICK, key -> new ArrayList<>())
                .add(roomRow(tick, step));
        List<List<String>> rackRows =
                rows.computeIfAbsent(SiteArchiveSchema.Section.RACK_TICK, key -> new ArrayList<>());
        for (RackOperationalSnapshot rack : orderedRacks(step)) rackRows.add(rackRow(tick, rack));
        List<List<String>> serverRows =
                rows.computeIfAbsent(SiteArchiveSchema.Section.SERVER_TICK, key -> new ArrayList<>());
        serverRows.addAll(serverRows(tick, step));
        List<List<String>> unitRows = rows.computeIfAbsent(
                SiteArchiveSchema.Section.COOLING_UNIT_TICK, key -> new ArrayList<>());
        unitRows.addAll(coolingUnitRows(tick, step));
        List<List<String>> zoneRows = rows.computeIfAbsent(
                SiteArchiveSchema.Section.COOLING_ZONE_TICK, key -> new ArrayList<>());
        zoneRows.addAll(coolingZoneRows(tick, step));
    }

    // The room

    private static List<String> roomRow(SimulationTick tick, DatacenterSimulationStepSnapshot step) {
        DatacenterOperationalSnapshot operational = step.operationalSnapshot();
        Optional<FacilityEnergySnapshot> ledger = operational.facilityEnergySnapshot();
        Optional<RoomAirTemperatureSnapshot> air = operational.roomAirSnapshot();
        Optional<DatacenterOperationalSnapshot.CoolingCapacityTotals> capacity =
                operational.coolingCapacityTotals();
        Optional<RackLocation> hottest = operational.hottestRackLocation();
        Optional<CoupledRoomThermalSnapshot> coupled = step.coupledThermalSnapshot();
        int installed = 0;
        int online = 0;
        for (RackOperationalSnapshot rack : operational.racks().values()) {
            installed += rack.installedServerCount();
            online += rack.onlineServerCount();
        }
        List<String> row = new ArrayList<>();
        row.add(Long.toString(tick.index()));
        row.add(SiteArchiveText.number(operational.elapsedSeconds()));
        row.add(Long.toString(tick.elapsedTime().toNanos()));
        row.add(SiteArchiveText.number(step.temperatureSnapshot().ambientTemperatureCelsius()));
        row.add(SiteArchiveText.number(online == 0
                ? Double.NaN
                : operational.averageOnlineServerTemperatureCelsius()));
        row.add(SiteArchiveText.number(operational.totalItUtilization()));
        row.add(Integer.toString(installed));
        row.add(Integer.toString(online));
        row.add(SiteArchiveText.number(operational.idleItPowerWatts()));
        row.add(SiteArchiveText.number(operational.maxItPowerWatts()));
        row.add(SiteArchiveText.number(operational.currentItPowerWatts()));
        row.add(SiteArchiveText.number(operational.coolingPowerWatts()));
        row.add(SiteArchiveText.number(operational.totalFacilityPowerWatts()));
        row.add(SiteArchiveText.number(operational.pue()));
        row.add(SiteArchiveText.number(step.energySnapshot().consumedEnergyWh()));
        row.add(SiteArchiveText.flag(ledger.isPresent()));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::consumedItEnergyWh)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::consumedRoomCoolingEnergyWh)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::consumedRackCoolingEnergyWh)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::currentItPowerWatts)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::roomCoolingPowerWatts)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::rackCoolingPowerWatts)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(ledger.map(FacilityEnergySnapshot::energyPue)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.flag(air.isPresent()));
        row.add(SiteArchiveText.number(air.map(RoomAirTemperatureSnapshot::temperatureCelsius)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.flag(capacity.isPresent()));
        row.add(SiteArchiveText.number(capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::usedWatts)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::availableWatts)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(capacity
                .map(DatacenterOperationalSnapshot.CoolingCapacityTotals::utilization)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.flag(hottest.isPresent()));
        row.add(hottest.map(RackLocation::column).orElse(""));
        row.add(hottest.map(location -> location.rackCode().value()).orElse(""));
        row.add(SiteArchiveText.number(operational.hottestRackAverageTemperatureCelsius()));
        row.add(SiteArchiveText.flag(coupled.isPresent()));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::inputElectricalEnergyJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::serverEnergyChangeJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::roomAirEnergyChangeJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::heatTransferredToAirJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::removedHeatJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::environmentHeatLossJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackAirEnergyChangeJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackCoolingElectricalEnergyJoules)
                .orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackRemovedHeatJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackHeatRejectedToRoomJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackHeatRejectedExternalJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::rackHeatTransferredToRoomJoules).orElse(Double.NaN)));
        row.add(SiteArchiveText.number(coupled
                .map(CoupledRoomThermalSnapshot::energyBalanceResidualJoules).orElse(Double.NaN)));
        return List.copyOf(row);
    }

    // Racks

    private static List<RackOperationalSnapshot> orderedRacks(DatacenterSimulationStepSnapshot step) {
        List<RackOperationalSnapshot> racks =
                new ArrayList<>(step.operationalSnapshot().racks().values());
        racks.sort(Comparator.comparing((RackOperationalSnapshot rack) -> rack.location().column())
                .thenComparing(rack -> rack.location().rackCode().value()));
        return racks;
    }

    private static List<String> rackRow(SimulationTick tick, RackOperationalSnapshot rack) {
        return List.of(
                Long.toString(tick.index()),
                rack.location().column(),
                rack.location().rackCode().value(),
                Integer.toString(rack.installedServerCount()),
                Integer.toString(rack.onlineServerCount()),
                SiteArchiveText.number(rack.idlePowerWatts()),
                SiteArchiveText.number(rack.maxPowerWatts()),
                SiteArchiveText.number(rack.currentPowerWatts()),
                SiteArchiveText.number(rack.averageOnlineTemperatureCelsius()),
                SiteArchiveText.number(rack.representativeTemperatureCelsius()),
                SiteArchiveText.number(rack.averageOnlineUtilization()));
    }

    // Servers

    private static List<List<String>> serverRows(SimulationTick tick,
            DatacenterSimulationStepSnapshot step) {
        Map<ServerLocation, ServerTemperatureSnapshot> temperatures = new LinkedHashMap<>();
        for (ServerTemperatureSnapshot server : step.temperatureSnapshot().servers())
            temperatures.put(server.location(), server);
        Map<ServerLocation, ServerHealthSnapshot> health = new LinkedHashMap<>();
        for (ServerHealthSnapshot server : step.healthSnapshot().servers())
            health.put(server.location(), server);
        Map<String, ServerEnergySnapshot> byCode = new TreeMap<>();
        for (ServerEnergySnapshot server : step.energySnapshot().servers())
            byCode.put(server.location().code(), server);

        List<List<String>> rows = new ArrayList<>(byCode.size());
        for (ServerEnergySnapshot energy : byCode.values()) {
            ServerLocation location = energy.location();
            ServerTemperatureSnapshot temperature = temperatures.get(location);
            ServerHealthSnapshot state = health.get(location);
            if (temperature == null || state == null)
                throw new IllegalArgumentException("server '" + location.code() + "' is in the energy"
                        + " capture of tick " + tick.index() + " and not in the temperature or health"
                        + " one; the archive will not write half a server");
            List<String> reasons = new ArrayList<>();
            state.alertReasons().forEach(reason -> reasons.add(reason.name()));
            reasons.sort(Comparator.naturalOrder());
            rows.add(List.of(
                    Long.toString(tick.index()),
                    SiteArchiveText.number(step.operationalSnapshot().elapsedSeconds()),
                    location.column(),
                    location.rackCode().value(),
                    location.slot(),
                    energy.serverCode(),
                    state.status().name(),
                    SiteArchiveText.number(energy.utilization()),
                    SiteArchiveText.number(energy.idlePowerWatts()),
                    SiteArchiveText.number(energy.maxPowerWatts()),
                    SiteArchiveText.number(energy.currentPowerWatts()),
                    SiteArchiveText.number(temperature.currentPowerWatts()),
                    SiteArchiveText.number(temperature.temperatureCelsius()),
                    state.thermalAlertLevel().name(),
                    state.thermalProtectionState().name(),
                    SiteArchiveText.list(reasons)));
        }
        return rows;
    }

    // Cooling

    private static List<List<String>> coolingUnitRows(SimulationTick tick,
            DatacenterSimulationStepSnapshot step) {
        List<List<String>> rows = new ArrayList<>();
        Optional<CoolingSnapshot> room = step.operationalSnapshot().roomCoolingSnapshot();
        if (room.isPresent()) {
            List<CoolingUnitSnapshot> units = new ArrayList<>(room.orElseThrow().units());
            units.sort(Comparator.comparing(CoolingUnitSnapshot::unitCode));
            for (CoolingUnitSnapshot unit : units) rows.add(roomUnitRow(tick, unit));
        }
        Optional<RackCoolingSnapshot> rack = step.operationalSnapshot().rackCoolingSnapshot();
        if (rack.isPresent()) {
            List<RackCoolingUnitThermalSnapshot> units = new ArrayList<>(rack.orElseThrow().units());
            units.sort(Comparator.comparing(RackCoolingUnitThermalSnapshot::unitCode));
            for (RackCoolingUnitThermalSnapshot unit : units) rows.add(rackUnitRow(tick, unit));
        }
        return rows;
    }

    private static List<String> roomUnitRow(SimulationTick tick, CoolingUnitSnapshot unit) {
        List<String> row = new ArrayList<>(equipment(tick, "ROOM", unit));
        row.add(SiteArchiveText.flag(false));
        row.add("");
        row.add("");
        row.add("");
        for (int remaining = 0; remaining < 9; remaining++)
            row.add(SiteArchiveText.number(Double.NaN));
        return List.copyOf(row);
    }

    private static List<String> rackUnitRow(SimulationTick tick,
            RackCoolingUnitThermalSnapshot unit) {
        List<String> row = new ArrayList<>(equipment(tick, "RACK", unit.equipment()));
        row.add(SiteArchiveText.flag(true));
        row.add(unit.rackLocation().column());
        row.add(unit.rackLocation().rackCode().value());
        row.add(unit.heatRejectionDestination().name());
        row.add(SiteArchiveText.number(unit.airTemperatureCelsius()));
        row.add(SiteArchiveText.number(unit.actualCoolingPowerWatts()));
        row.add(SiteArchiveText.number(unit.heatTransferredToRoomWatts()));
        row.add(SiteArchiveText.number(unit.electricalEnergyJoules()));
        row.add(SiteArchiveText.number(unit.removedHeatJoules()));
        row.add(SiteArchiveText.number(unit.rejectedHeatJoules()));
        row.add(SiteArchiveText.number(unit.airEnergyChangeJoules()));
        row.add(SiteArchiveText.number(unit.serverHeatTransferredToAirJoules()));
        row.add(SiteArchiveText.number(unit.heatTransferredToRoomJoules()));
        return List.copyOf(row);
    }

    private static List<String> equipment(SimulationTick tick, String kind, CoolingUnitSnapshot unit) {
        return List.of(
                Long.toString(tick.index()),
                kind,
                unit.unitCode(),
                unit.type().name(),
                SiteArchiveText.flag(unit.enabled()),
                SiteArchiveText.number(unit.currentAirflowCubicMetersPerSecond()),
                SiteArchiveText.number(unit.currentElectricalPowerWatts()),
                SiteArchiveText.number(unit.currentCoolingPowerWatts()),
                SiteArchiveText.number(unit.ratedElectricalPowerWatts()));
    }

    private static List<List<String>> coolingZoneRows(SimulationTick tick,
            DatacenterSimulationStepSnapshot step) {
        Optional<CoolingSnapshot> room = step.operationalSnapshot().roomCoolingSnapshot();
        if (room.isEmpty()) return List.of();
        List<List<String>> rows = new ArrayList<>();
        for (CoolingZoneSnapshot zone : room.orElseThrow().zones())
            rows.add(List.of(
                    Long.toString(tick.index()),
                    zone.zoneCode(),
                    SiteArchiveText.number(zone.generatedHeatWatts()),
                    SiteArchiveText.number(zone.availableCoolingCapacityWatts()),
                    SiteArchiveText.number(zone.usedCoolingCapacityWatts()),
                    SiteArchiveText.number(zone.coolingDeficitWatts()),
                    SiteArchiveText.number(zone.supplyAirflowCubicMetersPerSecond()),
                    SiteArchiveText.number(zone.exhaustAirflowCubicMetersPerSecond()),
                    SiteArchiveText.number(zone.inletAirTemperatureCelsius()),
                    SiteArchiveText.number(zone.exhaustAirTemperatureCelsius()),
                    SiteArchiveText.number(zone.recirculationFraction())));
        return rows;
    }
}

package com.cpz.sim.datacenter.config.validation;

import com.cpz.sim.datacenter.config.definition.*;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * @author CPZ
 */
public final class DatacenterConfigValidator {

    private static void validateDatacenterFields(DatacenterDefinition definition, List<String> errors) {
        if (isBlank(definition.name())) errors.add("Datacenter name cannot be null or blank");
        if (definition.layout() == null) errors.add("Datacenter layout cannot be null");
        if (definition.serverModels() == null) errors.add("Server models list cannot be null");
        if (definition.servers() == null) errors.add("Servers list cannot be null");
    }

    private record RackKey(String column, String rackCode) {
        String code() {
            return column + "/" + rackCode;
        }
    }

    private record LayoutIndex(
            Map<RackKey, RackDefinition> racksByLocation,
            Map<String, List<RackDefinition>> racksByCode,
            Set<String> columns
    ) {
    }

    private record ServerRackReference(String column, RackDefinition rack) {
    }

    private static LayoutIndex validateLayout(DatacenterLayoutDefinition layout, List<String> errors) {
        Map<RackKey, RackDefinition> racksByLocation = new HashMap<>();
        Map<String, List<RackDefinition>> racksByCode = new HashMap<>();
        Set<String> columns = new HashSet<>();
        if (layout == null) return new LayoutIndex(racksByLocation, racksByCode, columns);
        if (layout.racks() == null) {
            errors.add("Layout racks list cannot be null");
            return new LayoutIndex(racksByLocation, racksByCode, columns);
        }
        for (int i = 0; i < layout.racks().size(); i++) {
            RackDefinition rack = layout.racks().get(i);
            if (rack == null) {
                errors.add("Rack at index " + i + " cannot be null");
                continue;
            }
            String context = "Rack at index " + i;
            if (isBlank(rack.code())) {
                errors.add(context + " must have a non-blank code");
            } else {
                racksByCode.computeIfAbsent(rack.code(), ignored -> new ArrayList<>()).add(rack);
            }
            if (isBlank(rack.column())) errors.add(context + " must have a non-blank column");
            else columns.add(rack.column());
            if (!isBlank(rack.column()) && !isBlank(rack.code())) {
                RackKey rackKey = new RackKey(rack.column(), rack.code());
                if (racksByLocation.putIfAbsent(rackKey, rack) != null) errors.add("Duplicated rack location: " + rackKey.code());
            }
            if (isBlank(rack.row())) errors.add(context + " must have a non-blank row");
            validateRackSlots(rack, context, errors);
        }
        validateHotAisles(layout.hotAisles(), columns, errors);
        return new LayoutIndex(racksByLocation, racksByCode, columns);
    }

    private static void validateHotAisles(
            List<HotAisleDefinition> hotAisles,
            Set<String> layoutColumns,
            List<String> errors
    ) {
        if (hotAisles == null) return;
        Set<String> hotAisleCodes = new HashSet<>();
        Map<String, String> hotAisleCodeByColumn = new HashMap<>();
        for (int i = 0; i < hotAisles.size(); i++) {
            HotAisleDefinition hotAisle = hotAisles.get(i);
            if (hotAisle == null) {
                errors.add("Hot aisle at index " + i + " cannot be null");
                continue;
            }
            String context = "Hot aisle at index " + i;
            if (isBlank(hotAisle.code())) {
                errors.add(context + " must have a non-blank code");
            } else if (!hotAisleCodes.add(hotAisle.code())) {
                errors.add("Duplicated hot aisle code: " + hotAisle.code());
            }
            validateHotAisleColumns(hotAisle, context, layoutColumns, hotAisleCodeByColumn, errors);
        }
    }

    private static void validateHotAisleColumns(
            HotAisleDefinition hotAisle,
            String context,
            Set<String> layoutColumns,
            Map<String, String> hotAisleCodeByColumn,
            List<String> errors
    ) {
        if (hotAisle.columns() == null) {
            errors.add(context + " columns list cannot be null");
            return;
        }
        if (hotAisle.columns().isEmpty()) {
            errors.add(context + " must have a non-empty columns list");
            return;
        }
        for (int columnIndex = 0; columnIndex < hotAisle.columns().size(); columnIndex++) {
            String column = hotAisle.columns().get(columnIndex);
            if (isBlank(column)) {
                errors.add(context + " has null or blank column at index " + columnIndex);
                continue;
            }
            if (!layoutColumns.contains(column)) {
                errors.add(context + " references unknown layout column: " + column);
            }
            String previousHotAisleCode = hotAisleCodeByColumn.putIfAbsent(column, hotAisle.code());
            if (previousHotAisleCode != null) {
                errors.add("Column " + column + " belongs to multiple hot aisles: "
                        + previousHotAisleCode + " and " + hotAisle.code());
            }
        }
    }

    private static void validateRackSlots(RackDefinition rack, String context, List<String> errors) {
        if (rack.hasSlotCount() == rack.hasSlots()) {
            errors.add(context + " must define exactly one of slotCount or slots");
            return;
        }
        if (rack.hasSlotCount()) {
            if (rack.slotCount() == null || rack.slotCount() <= 0) errors.add(context + " must have slotCount > 0");
            return;
        }
        if (rack.slots() == null || rack.slots().isEmpty()) {
            errors.add(context + " must have a non-empty slots list");
            return;
        }
        Set<String> slotCodes = new HashSet<>();
        for (int i = 0; i < rack.slots().size(); i++) {
            String slotCode = rack.slots().get(i);
            if (slotCode == null) {
                errors.add(context + " has null slot code at index " + i);
                continue;
            }
            if (slotCode.isBlank()) {
                errors.add(context + " has blank slot code at index " + i);
                continue;
            }
            if (!slotCodes.add(slotCode)) {
                String rackContext = isBlank(rack.code()) ? context : "Rack " + rack.code();
                errors.add(rackContext + " contains duplicate slot code: " + slotCode);
            }
        }
    }

    private static void validateServerModels(List<ServerModelDefinition> serverModels, List<String> errors) {
        if (serverModels == null) return;
        Set<String> modelCodes = new HashSet<>();
        for (int i = 0; i < serverModels.size(); i++) {
            ServerModelDefinition model = serverModels.get(i);
            if (model == null) {
                errors.add("Server model at index " + i + " cannot be null");
                continue;
            }
            String context = "Server model at index " + i;
            if (isBlank(model.modelCode())) errors.add(context + " must have a non-blank modelCode");
            else if (!modelCodes.add(model.modelCode()))
                errors.add("Duplicated server modelCode: " + model.modelCode());
            if (isBlank(model.manufacturer())) errors.add(context + " must have a non-blank manufacturer");
            if (isBlank(model.model())) errors.add(context + " must have a non-blank model");
            if (!Float.isFinite(model.idlePowerWatts()) || model.idlePowerWatts() < 0.0f)
                errors.add(context + " must have finite idlePowerWatts >= 0");
            if (!Float.isFinite(model.maxPowerWatts()) || model.maxPowerWatts() < 0.0f)
                errors.add(context + " must have finite maxPowerWatts >= 0");
            if (Float.isFinite(model.idlePowerWatts()) && Float.isFinite(model.maxPowerWatts()) && model.maxPowerWatts() <= model.idlePowerWatts())
                errors.add(context + " must have maxPowerWatts > idlePowerWatts");
            validateServerModelThermalProperties(model, context, errors);
            if (model.thermalProtection() != null && model.thermalProtection().shutdownPowerWatts() > model.idlePowerWatts())
                errors.add(context + " thermalProtection.shutdownPowerWatts must not exceed idlePowerWatts");
        }
    }

    private static void validateServerModelThermalProperties(
            ServerModelDefinition model,
            String context,
            List<String> errors
    ) {
        Double thermalCapacity = model.thermalCapacityJoulesPerCelsius();
        Double heatDissipation = model.heatDissipationWattsPerCelsius();
        if (thermalCapacity == null && heatDissipation == null) return;
        if (thermalCapacity == null || heatDissipation == null) {
            errors.add(
                    context + " must specify both thermalCapacityJoulesPerCelsius"
                            + " and heatDissipationWattsPerCelsius, or neither"
            );
            return;
        }
        if (!Double.isFinite(thermalCapacity) || thermalCapacity <= 0.0) {
            errors.add(context + " must have finite thermalCapacityJoulesPerCelsius > 0");
        }
        if (!Double.isFinite(heatDissipation) || heatDissipation <= 0.0) {
            errors.add(context + " must have finite heatDissipationWattsPerCelsius > 0");
        }
    }

    private static void validateServers(
            List<ServerDefinition> servers,
            List<ServerModelDefinition> serverModels,
            LayoutIndex layout,
            List<String> errors
    ) {
        if (servers == null) return;
        Set<String> knownModelCodes = collectKnownModelCodes(serverModels);
        Set<ServerLocation> locations = new HashSet<>();
        for (int i = 0; i < servers.size(); i++) {
            ServerDefinition server = servers.get(i);
            if (server == null) {
                errors.add("Server at index " + i + " cannot be null");
                continue;
            }
            String context = "Server at index " + i;
            validateRequiredServerFields(server, context, errors);
            ServerRackReference rackReference = resolveServerRackReference(server, layout, context, errors);
            validateServerSlot(server, rackReference, context, errors);
            validateServerStatus(server, context, errors);
            validateServerModelReference(server, knownModelCodes, context, errors);
            validateWorkloadFactor(server, context, errors);
            validateDuplicatedLocation(server, rackReference, locations, context, errors);
        }
    }

    private static void validateRequiredServerFields(ServerDefinition server, String context, List<String> errors) {
        if (server.column() != null && server.column().isBlank()) errors.add(context + " must have a non-blank column");
        if (isBlank(server.rackCode())) errors.add(context + " must have a non-blank rackCode");
        if (isBlank(server.slot())) errors.add(context + " must have a non-blank slot");
        if (isBlank(server.modelCode())) errors.add(context + " must have a non-blank modelCode");
        if (isBlank(server.status())) errors.add(context + " must have a non-blank status");
    }

    private static ServerRackReference resolveServerRackReference(
            ServerDefinition server,
            LayoutIndex layout,
            String context,
            List<String> errors
    ) {
        if (isBlank(server.rackCode())) return null;
        if (!isBlank(server.column())) {
            RackDefinition rack = layout.racksByLocation().get(new RackKey(server.column(), server.rackCode()));
            if (rack != null) return new ServerRackReference(server.column(), rack);
            if (!layout.columns().contains(server.column())) {
                errors.add(context + " references unknown column: " + server.column());
            } else {
                errors.add(context + " references unknown rack " + server.rackCode() + " in column " + server.column());
            }
            return null;
        }
        List<RackDefinition> racks = layout.racksByCode().get(server.rackCode());
        if (racks == null || racks.isEmpty()) {
            errors.add(context + " references unknown rackCode: " + server.rackCode());
            return null;
        }
        if (racks.size() > 1) {
            errors.add(context + " must define column because rack code " + server.rackCode() + " exists in multiple columns");
            return null;
        }
        RackDefinition rack = racks.getFirst();
        return new ServerRackReference(rack.column(), rack);
    }

    private static void validateServerSlot(
            ServerDefinition server,
            ServerRackReference rackReference,
            String context,
            List<String> errors
    ) {
        if (isBlank(server.slot())) return;
        if (rackReference == null) return;
        RackDefinition rack = rackReference.rack();
        if (!canResolveSlots(rack)) return;
        if (!RackSlotResolver.resolveSlotCodes(rack).contains(server.slot())) {
            errors.add(context + " references unknown slot " + server.slot()
                    + " in rack " + server.rackCode() + ", column " + rackReference.column());
        }
    }

    private static boolean canResolveSlots(RackDefinition rack) {
        if (rack.hasSlotCount() == rack.hasSlots()) return false;
        if (rack.hasSlotCount()) return rack.slotCount() != null && rack.slotCount() > 0;
        if (rack.slots() == null || rack.slots().isEmpty()) return false;
        Set<String> slotCodes = new HashSet<>();
        for (String slotCode : rack.slots()) {
            if (isBlank(slotCode) || !slotCodes.add(slotCode)) return false;
        }
        return true;
    }

    private static void validateServerStatus(ServerDefinition server, String context, List<String> errors) {
        if (!isBlank(server.status()) && !isValidEnumValue(HardwareStatus.class, server.status()))
            errors.add(context + " has invalid status: " + server.status());
    }

    private static void validateServerModelReference(ServerDefinition server, Set<String> knownModelCodes, String context, List<String> errors) {
        if (isBlank(server.modelCode())) {
            return;
        }
        if (!knownModelCodes.contains(server.modelCode()))
            errors.add(context + " references unknown modelCode: " + server.modelCode());
    }

    private static void validateDuplicatedLocation(
            ServerDefinition server,
            ServerRackReference rackReference,
            Set<ServerLocation> locations,
            String context,
            List<String> errors
    ) {
        ServerLocation location = resolveValidatedLocation(server, rackReference);
        if (location == null) return;
        if (!locations.add(location)) errors.add("Duplicate server location: " + describeLocation(location));
    }

    /**
     * Returns the physical identity of a server entry, or {@code null} when the
     * entry is still too incomplete to build one.
     *
     * <p>Identity is the {@link ServerLocation} triple, never its textual
     * rendering: the column, rack code and slot are opaque and may contain the
     * {@code /} separator used by diagnostics, so {@code (A, B/C, D)} and
     * {@code (A/B, C, D)} print the same text while being different positions.
     *
     * <p>The guard matters because validation accumulates every error instead of
     * failing on the first one. A column may still be blank here: a rack declared
     * without a column is reported by the layout checks but remains reachable
     * through the legacy rack-code path, and {@link ServerLocation} would reject
     * it. Such an entry is skipped so the surrounding checks keep reporting.
     */
    private static ServerLocation resolveValidatedLocation(ServerDefinition server, ServerRackReference rackReference) {
        if (server == null || isBlank(server.rackCode()) || isBlank(server.slot())) return null;
        if (rackReference == null || isBlank(rackReference.column())) return null;
        return new ServerLocation(rackReference.column(), new RackCode(server.rackCode()), server.slot());
    }

    /** Renders a location for operator-facing diagnostics only; it is not an identity. */
    private static String describeLocation(ServerLocation location) {
        return location.column() + "/" + location.rackCode().value() + "/" + location.slot();
    }

    private static Set<String> collectKnownModelCodes(List<ServerModelDefinition> serverModels) {
        Set<String> knownModelCodes = new HashSet<>();
        if (serverModels == null) return knownModelCodes;
        for (ServerModelDefinition model : serverModels) {
            if (model != null && !isBlank(model.modelCode())) knownModelCodes.add(model.modelCode());
        }
        return knownModelCodes;
    }

    private static <E extends Enum<E>> boolean isValidEnumValue(Class<E> enumClass, String value) {
        try {
            Enum.valueOf(enumClass, value);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void validateWorkloadFactor(ServerDefinition server, String context, List<String> errors) {
        if (!Float.isFinite(server.workloadFactor()) || server.workloadFactor() < 0.0f) {
            errors.add(context + " must have finite workloadFactor >= 0");
        }
    }

    private static void validateTemperature(
            TemperatureSystemOptionsDefinition temperature,
            List<String> errors
    ) {
        if (temperature == null) return;
        String context = "Temperature config";
        if (!Double.isFinite(temperature.ambientTemperatureCelsius()))
            errors.add(context + " must have finite ambientTemperatureCelsius");
        if (!Double.isFinite(temperature.defaultInitialTemperatureCelsius()))
            errors.add(context + " must have finite defaultInitialTemperatureCelsius");
        if (!Double.isFinite(temperature.thermalCapacityJoulesPerCelsius())
                || temperature.thermalCapacityJoulesPerCelsius() <= 0.0)
            errors.add(context + " must have finite thermalCapacityJoulesPerCelsius > 0");
        if (!Double.isFinite(temperature.heatDissipationWattsPerCelsius())
                || temperature.heatDissipationWattsPerCelsius() < 0.0)
            errors.add(context + " must have finite heatDissipationWattsPerCelsius >= 0");
    }

    private static void validateRoomAirTemperature(
            RoomAirTemperatureOptionsDefinition options,
            List<String> errors
    ) {
        if (options == null) return;
        String context = "roomAirTemperature";
        if (!Double.isFinite(options.initialTemperatureCelsius()))
            errors.add(context + " must have finite initialTemperatureCelsius");
        if (!Double.isFinite(options.environmentTemperatureCelsius()))
            errors.add(context + " must have finite environmentTemperatureCelsius");
        if (!Double.isFinite(options.effectiveThermalCapacityJoulesPerCelsius())
                || options.effectiveThermalCapacityJoulesPerCelsius() <= 0.0)
            errors.add(context + " must have finite effectiveThermalCapacityJoulesPerCelsius > 0");
        if (!Double.isFinite(options.environmentHeatTransferWattsPerCelsius())
                || options.environmentHeatTransferWattsPerCelsius() < 0.0)
            errors.add(context + " must have finite environmentHeatTransferWattsPerCelsius >= 0");
    }

    public void validate(DatacenterDefinition definition) {
        List<String> errors = diagnostics(definition);
        if (!errors.isEmpty()) throw new DatacenterConfigValidationException(String.join(System.lineSeparator(), errors));
    }

    /**
     * Collects every diagnostic of one definition, in rule order, before they are formatted.
     *
     * <p>This is the single implementation of the physical rules. {@link #validate(DatacenterDefinition)}
     * joins the result into one message, and {@link DatacenterSiteConfigValidator} prefixes each entry
     * with the room it belongs to and accumulates the rooms of a site. The returned list is a fresh
     * instance the caller owns, so no state is shared between calls.</p>
     *
     * @param definition definition to inspect
     * @return the diagnostics of {@code definition}, empty when it is valid
     *
     * @throws DatacenterConfigValidationException if {@code definition} is {@code null}
     */
    List<String> diagnostics(DatacenterDefinition definition) {
        List<String> errors = new ArrayList<>();
        if (definition == null) throw new DatacenterConfigValidationException("Datacenter definition cannot be null");
        validateDatacenterFields(definition, errors);
        LayoutIndex layout = validateLayout(definition.layout(), errors);
        validateServerModels(definition.serverModels(), errors);
        validateServers(definition.servers(), definition.serverModels(), layout, errors);
        validateTemperature(definition.temperature(), errors);
        validateRoomAirTemperature(definition.roomAirTemperature(), errors);
        validateRackCooling(definition, layout, errors);
        validateHealth(definition.health(), errors);
        validateCoolingStructure(definition.cooling(), errors);
        validateCoolingOptions(definition.cooling(), errors);
        validateCoolingSupplyUnits(definition.cooling(), errors);
        validateCoolingSupplyUnitInfluences(definition.cooling(), errors);
        validateCoolingExhaustUnits(definition.cooling(), errors);
        validateCoolingExhaustUnitInfluences(definition.cooling(), errors);
        validateCoolingUnitCodesGloballyUnique(definition.cooling(), errors);
        validateCoolingZones(definition.cooling(), layout, errors);
        validateCoolingZoneMembership(definition.cooling(), definition.servers(), layout, errors);
        return errors;
    }

    private static void validateRackCooling(DatacenterDefinition definition, LayoutIndex layout, List<String> errors) {
        RackCoolingConfigDefinition cooling = definition.rackCooling();
        if (cooling == null) return;
        if (definition.roomAirTemperature() == null)
            errors.add("rackCooling requires roomAirTemperature for the coupled thermal pipeline");
        if (definition.dataInputMode() == com.cpz.sim.datacenter.input.DatacenterDataInputMode.TEMPERATURE_DRIVEN)
            errors.add("rackCooling does not support TEMPERATURE_DRIVEN");
        validatePositiveRackMagnitude(cooling.airDensityKilogramsPerCubicMeter(),
                "rackCooling.airDensityKilogramsPerCubicMeter", errors);
        validatePositiveRackMagnitude(cooling.airSpecificHeatJoulesPerKilogramKelvin(),
                "rackCooling.airSpecificHeatJoulesPerKilogramKelvin", errors);
        if (cooling.units() == null || cooling.units().isEmpty()) {
            errors.add("rackCooling.units must contain at least one unit");
            return;
        }
        Set<String> roomUnitCodes = new HashSet<>();
        if (definition.cooling() != null) {
            if (definition.cooling().supplyUnits() != null)
                for (var unit : definition.cooling().supplyUnits()) if (unit != null) roomUnitCodes.add(unit.code());
            if (definition.cooling().exhaustUnits() != null)
                for (var unit : definition.cooling().exhaustUnits()) if (unit != null) roomUnitCodes.add(unit.code());
        }
        Set<String> codes = new HashSet<>();
        Set<RackKey> racks = new HashSet<>();
        for (int i = 0; i < cooling.units().size(); i++) {
            RackCoolingUnitConfigDefinition unit = cooling.units().get(i);
            String context = "rackCooling.units[" + i + "]";
            if (unit == null) {
                errors.add(context + " cannot be null");
                continue;
            }
            if (isBlank(unit.code())) errors.add(context + ".code must be non-blank");
            else {
                if (!codes.add(unit.code())) errors.add("Duplicated rack cooling unit code: " + unit.code());
                if (roomUnitCodes.contains(unit.code()))
                    errors.add("Duplicated cooling unit code across rack and room units: " + unit.code());
            }
            if (isBlank(unit.column())) errors.add(context + ".column must be non-blank");
            if (isBlank(unit.rackCode())) errors.add(context + ".rackCode must be non-blank");
            if (!isBlank(unit.column()) && !isBlank(unit.rackCode())) {
                RackKey rack = new RackKey(unit.column(), unit.rackCode());
                if (!layout.racksByLocation().containsKey(rack))
                    errors.add(context + " references unknown rack location: " + rack.code());
                if (!racks.add(rack)) errors.add("Multiple rack cooling units for rack: " + rack.code());
            }
            if (unit.heatRejectionDestination() == null)
                errors.add(context + ".heatRejectionDestination must be ROOM or EXTERNAL");
            if (!Double.isFinite(unit.initialAirTemperatureCelsius()))
                errors.add(context + ".initialAirTemperatureCelsius must be finite");
            if (!Double.isFinite(unit.supplyAirTemperatureCelsius()))
                errors.add(context + ".supplyAirTemperatureCelsius must be finite");
            validatePositiveRackMagnitude(unit.effectiveAirThermalCapacityJoulesPerCelsius(),
                    context + ".effectiveAirThermalCapacityJoulesPerCelsius", errors);
            validatePositiveRackMagnitude(unit.ratedAirflowCubicMetersPerSecond(),
                    context + ".ratedAirflowCubicMetersPerSecond", errors);
            validatePositiveRackMagnitude(unit.ratedCoolingCapacityWatts(), context + ".ratedCoolingCapacityWatts", errors);
            validatePositiveRackMagnitude(unit.ratedElectricalPowerWatts(), context + ".ratedElectricalPowerWatts", errors);
            if (!Double.isFinite(unit.roomHeatTransferWattsPerCelsius()) || unit.roomHeatTransferWattsPerCelsius() < 0.0)
                errors.add(context + ".roomHeatTransferWattsPerCelsius must be finite and >= 0");
        }
    }

    private static void validatePositiveRackMagnitude(double value, String context, List<String> errors) {
        if (!Double.isFinite(value) || value <= 0.0) errors.add(context + " must be finite and > 0");
    }

    private static void validateHealth(HealthSystemOptionsDefinition health, List<String> errors) {
        if (health == null) return;
        if (health.utilization() == null) errors.add("Health config utilization threshold cannot be null");
        else validateUtilizationHealthThreshold(health.utilization(), errors);
        if (health.temperatureCelsius() == null) errors.add("Health config temperatureCelsius threshold cannot be null");
        else validateTemperatureHealthThreshold(health.temperatureCelsius(), errors);
        if (health.criticalTemperatureCelsius() != null) {
            HealthThresholdDefinition critical = health.criticalTemperatureCelsius();
            validateHealthThreshold(critical, "Health config criticalTemperatureCelsius", errors);
            if (health.temperatureCelsius() != null
                    && (critical.alertAtOrAbove() <= health.temperatureCelsius().alertAtOrAbove()
                    || critical.clearAtOrBelow() < health.temperatureCelsius().alertAtOrAbove()))
                errors.add("Health config critical temperature activation must exceed elevated activation; critical recovery must be at or above elevated activation");
        }
    }

    private static void validateCoolingStructure(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null) return;
        if (cooling.zones() == null) errors.add("Cooling config zones list cannot be null");
        else if (cooling.zones().isEmpty()) errors.add("Cooling config must contain at least one zone");
        if (cooling.supplyUnits() == null) errors.add("Cooling config supplyUnits list cannot be null");
        if (cooling.exhaustUnits() == null) errors.add("Cooling config exhaustUnits list cannot be null");
        if (cooling.options() == null) errors.add("Cooling config options cannot be null");
        if (cooling.supplyUnits() != null && cooling.exhaustUnits() != null && cooling.supplyUnits().isEmpty() && cooling.exhaustUnits().isEmpty())
            errors.add("Cooling config must contain at least one cooling unit");
    }

    private static void validateCoolingOptions(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.options() == null) return;
        CoolingSystemOptionsDefinition options = cooling.options();
        if (!Double.isFinite(options.airDensityKilogramsPerCubicMeter()) || options.airDensityKilogramsPerCubicMeter() <= 0.0)
            errors.add("Cooling air density must be finite and greater than zero");
        if (!Double.isFinite(options.airSpecificHeatJoulesPerKilogramKelvin()) || options.airSpecificHeatJoulesPerKilogramKelvin() <= 0.0)
            errors.add("Cooling air specific heat must be finite and greater than zero");
        if (!Double.isFinite(options.initialInletAirTemperatureCelsius()))
            errors.add("Cooling initial inlet air temperature must be finite");
        double maximumRecirculationFraction = options.maximumRecirculationFraction();
        if (!Double.isFinite(maximumRecirculationFraction) || maximumRecirculationFraction < 0.0 || maximumRecirculationFraction > 1.0)
            errors.add("Cooling maximum recirculation fraction must be finite and between 0.0 and 1.0");
        if (!Double.isFinite(options.effectiveZoneAirVolumeCubicMeters()) || options.effectiveZoneAirVolumeCubicMeters() <= 0.0)
            errors.add("Cooling effective zone air volume must be finite and greater than zero");
    }

    private static void validateCoolingSupplyUnits(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.supplyUnits() == null) return;
        Set<String> unitCodes = new HashSet<>();
        for (int i = 0; i < cooling.supplyUnits().size(); i++) {
            SupplyCoolingUnitConfigDefinition unit = cooling.supplyUnits().get(i);
            if (unit == null) {
                errors.add("Cooling supply unit at index " + i + " cannot be null");
                continue;
            }
            String context = "Cooling supply unit at index " + i;
            validateCoolingSupplyUnitCode(unit, context, unitCodes, errors);
            validateCoolingSupplyUnitMagnitudes(unit, context, errors);
        }
    }

    private static void validateCoolingSupplyUnitInfluences(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.supplyUnits() == null || cooling.zones() == null) return;
        Set<String> zoneCodes = validCoolingZoneCodes(cooling.zones());
        for (int unitIndex = 0; unitIndex < cooling.supplyUnits().size(); unitIndex++) {
            SupplyCoolingUnitConfigDefinition unit = cooling.supplyUnits().get(unitIndex);
            if (unit == null) continue;
            String context = "Cooling supply unit at index " + unitIndex;
            validateCoolingInfluences(unit.influences(), zoneCodes, context, errors);
        }
    }

    private static Set<String> validCoolingZoneCodes(List<CoolingZoneConfigDefinition> zones) {
        Set<String> zoneCodes = new HashSet<>();
        for (CoolingZoneConfigDefinition zone : zones)
            if (zone != null && !isBlank(zone.code())) zoneCodes.add(zone.code());
        return zoneCodes;
    }

    private static void validateCoolingInfluences(
            List<CoolingZoneInfluenceConfigDefinition> influences,
            Set<String> zoneCodes,
            String context,
            List<String> errors
    ) {
        if (influences == null) {
            errors.add(context + " influences list cannot be null");
            return;
        }
        if (influences.isEmpty()) {
            errors.add(context + " influences list cannot be empty");
            return;
        }
        Set<String> influencedZoneCodes = new HashSet<>();
        double totalWeight = 0.0;
        boolean weightsValid = true;
        for (int influenceIndex = 0; influenceIndex < influences.size(); influenceIndex++) {
            CoolingZoneInfluenceConfigDefinition influence = influences.get(influenceIndex);
            if (influence == null) {
                errors.add(context + " influence at index " + influenceIndex + " cannot be null");
                weightsValid = false;
                continue;
            }
            String influenceContext = context + " influence at index " + influenceIndex;
            validateCoolingInfluenceZone(influence, zoneCodes, influencedZoneCodes, influenceContext, errors);
            double weight = influence.weight();
            if (!Double.isFinite(weight) || weight <= 0.0) {
                errors.add(influenceContext + " must have finite weight > 0");
                weightsValid = false;
                continue;
            }
            totalWeight += weight;
        }
        if (weightsValid && Math.abs(totalWeight - 1.0) > 1.0e-9)
            errors.add(context + " influence weights must sum to 1.0" + " but sum to " + totalWeight);
    }

    private static void validateCoolingInfluenceZone(
            CoolingZoneInfluenceConfigDefinition influence,
            Set<String> zoneCodes,
            Set<String> influencedZoneCodes,
            String context,
            List<String> errors
    ) {
        if (isBlank(influence.zoneCode())) {
            errors.add(context + " must reference a non-blank zone code");
            return;
        }
        if (!influencedZoneCodes.add(influence.zoneCode())) errors.add("Duplicated cooling zone influence: " + influence.zoneCode());
        if (!zoneCodes.contains(influence.zoneCode())) errors.add(context + " references unknown cooling zone: " + influence.zoneCode());
    }

    private static void validateCoolingSupplyUnitCode(
            SupplyCoolingUnitConfigDefinition unit,
            String context,
            Set<String> unitCodes,
            List<String> errors
    ) {
        if (isBlank(unit.code())) {
            errors.add(context + " must have a non-blank code");
            return;
        }
        if (!unitCodes.add(unit.code())) errors.add("Duplicated cooling supply unit code: " + unit.code());
    }

    private static void validateCoolingSupplyUnitMagnitudes(
            SupplyCoolingUnitConfigDefinition unit,
            String context,
            List<String> errors
    ) {
        if (!Double.isFinite(unit.ratedAirflowCubicMetersPerSecond()) || unit.ratedAirflowCubicMetersPerSecond() <= 0.0)
            errors.add(context + " must have finite ratedAirflowCubicMetersPerSecond > 0");
        if (!Double.isFinite(unit.ratedElectricalPowerWatts()) || unit.ratedElectricalPowerWatts() < 0.0)
            errors.add(context + " must have finite ratedElectricalPowerWatts >= 0");
        if (!Double.isFinite(unit.ratedCoolingCapacityWatts()) || unit.ratedCoolingCapacityWatts() <= 0.0)
            errors.add(context + " must have finite ratedCoolingCapacityWatts > 0");
        if (!Double.isFinite(unit.supplyAirTemperatureCelsius()))
            errors.add(context + " must have finite supplyAirTemperatureCelsius");
    }

    private static void validateCoolingExhaustUnits(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.exhaustUnits() == null) return;
        Set<String> unitCodes = new HashSet<>();
        for (int i = 0; i < cooling.exhaustUnits().size(); i++) {
            ExhaustCoolingUnitConfigDefinition unit = cooling.exhaustUnits().get(i);
            if (unit == null) {
                errors.add("Cooling exhaust unit at index " + i + " cannot be null");
                continue;
            }
            String context = "Cooling exhaust unit at index " + i;
            validateCoolingExhaustUnitCode(unit, context, unitCodes, errors);
            validateCoolingExhaustUnitMagnitudes(unit, context, errors);
        }
    }

    private static void validateCoolingExhaustUnitCode(
            ExhaustCoolingUnitConfigDefinition unit,
            String context,
            Set<String> unitCodes,
            List<String> errors
    ) {
        if (isBlank(unit.code())) {
            errors.add(context + " must have a non-blank code");
            return;
        }
        if (!unitCodes.add(unit.code())) errors.add("Duplicated cooling exhaust unit code: " + unit.code());
    }

    private static void validateCoolingExhaustUnitMagnitudes(
            ExhaustCoolingUnitConfigDefinition unit,
            String context,
            List<String> errors
    ) {
        if (!Double.isFinite(unit.ratedAirflowCubicMetersPerSecond()) || unit.ratedAirflowCubicMetersPerSecond() <= 0.0)
            errors.add(context + " must have finite ratedAirflowCubicMetersPerSecond > 0");
        if (!Double.isFinite(unit.ratedElectricalPowerWatts()) || unit.ratedElectricalPowerWatts() < 0.0)
            errors.add(context + " must have finite ratedElectricalPowerWatts >= 0");
    }

    private static void validateCoolingExhaustUnitInfluences(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.exhaustUnits() == null || cooling.zones() == null) return;
        Set<String> zoneCodes = validCoolingZoneCodes(cooling.zones());
        for (int unitIndex = 0; unitIndex < cooling.exhaustUnits().size(); unitIndex++) {
            ExhaustCoolingUnitConfigDefinition unit = cooling.exhaustUnits().get(unitIndex);
            if (unit == null) continue;
            String context = "Cooling exhaust unit at index " + unitIndex;
            validateCoolingInfluences(unit.influences(), zoneCodes, context, errors);
        }
    }

    private static void validateCoolingUnitCodesGloballyUnique(CoolingConfigDefinition cooling, List<String> errors) {
        if (cooling == null || cooling.supplyUnits() == null || cooling.exhaustUnits() == null) return;
        Set<String> supplyUnitCodes = new HashSet<>();
        for (SupplyCoolingUnitConfigDefinition unit : cooling.supplyUnits())
            if (unit != null && !isBlank(unit.code())) supplyUnitCodes.add(unit.code());
        Set<String> reportedCodes = new HashSet<>();
        for (ExhaustCoolingUnitConfigDefinition unit : cooling.exhaustUnits()) {
            if (unit == null || isBlank(unit.code())) continue;
            if (supplyUnitCodes.contains(unit.code()) && reportedCodes.add(unit.code()))
                errors.add("Duplicated cooling unit code across supply and exhaust units: " + unit.code());
        }
    }

    private static void validateCoolingZones(
            CoolingConfigDefinition cooling,
            LayoutIndex layout,
            List<String> errors
    ) {
        if (cooling == null || cooling.zones() == null) return;
        Set<String> zoneCodes = new HashSet<>();
        for (int i = 0; i < cooling.zones().size(); i++) {
            CoolingZoneConfigDefinition zone = cooling.zones().get(i);
            if (zone == null) {
                errors.add("Cooling zone at index " + i + " cannot be null");
                continue;
            }
            String context = "Cooling zone at index " + i;
            validateCoolingZoneCode(zone, context, zoneCodes, errors);
            boolean columnsValid = validateCoolingZoneValues(zone.columns(), context + " columns", errors);
            boolean rackCodesValid = validateCoolingZoneValues(zone.rackCodes(), context + " rackCodes", errors);
            if (columnsValid && rackCodesValid) validateCoolingZoneRackLocations(zone, layout, context, errors);
        }
    }

    private static void validateCoolingZoneCode(
            CoolingZoneConfigDefinition zone,
            String context,
            Set<String> zoneCodes,
            List<String> errors
    ) {
        if (isBlank(zone.code())) {
            errors.add(context + " must have a non-blank code");
            return;
        }
        if (!zoneCodes.add(zone.code())) errors.add("Duplicated cooling zone code: " + zone.code());
    }

    private static boolean validateCoolingZoneValues(
            List<String> values,
            String context,
            List<String> errors
    ) {
        if (values == null) {
            errors.add(context + " list cannot be null");
            return false;
        }
        if (values.isEmpty()) {
            errors.add(context + " list cannot be empty");
            return false;
        }
        boolean valid = true;
        Set<String> uniqueValues = new HashSet<>();
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            if (isBlank(value)) {
                errors.add(context + " must contain a non-blank value at index " + i);
                valid = false;
                continue;
            }
            if (!uniqueValues.add(value)) {
                errors.add(context + " contains duplicate value: " + value);
                valid = false;
            }
        }
        return valid;
    }

    private static void validateCoolingZoneRackLocations(
            CoolingZoneConfigDefinition zone,
            LayoutIndex layout,
            String context,
            List<String> errors
    ) {
        for (String column : zone.columns()) {
            if (!layout.columns().contains(column)) {
                errors.add(context + " references unknown column: " + column);
                continue;
            }
            for (String rackCode : zone.rackCodes()) {
                RackKey rackKey = new RackKey(column, rackCode);
                if (!layout.racksByLocation().containsKey(rackKey))
                    errors.add(context + " references unknown rack " + rackCode + " in column " + column);
            }
        }
    }

    private static void validateCoolingZoneMembership(
            CoolingConfigDefinition cooling,
            List<ServerDefinition> servers,
            LayoutIndex layout,
            List<String> errors
    ) {
        if (cooling == null || cooling.zones() == null || servers == null) return;
        int[] installedServerCounts = new int[cooling.zones().size()];
        Map<ServerLocation, String> zoneByServerLocation = new HashMap<>();
        for (ServerDefinition server : servers) {
            if (server == null) continue;
            ServerLocation location =
                    resolveValidatedLocation(server, resolveServerRackReferenceForCooling(server, layout));
            if (location == null) continue;
            for (int zoneIndex = 0; zoneIndex < cooling.zones().size(); zoneIndex++) {
                CoolingZoneConfigDefinition zone = cooling.zones().get(zoneIndex);
                if (!canValidateCoolingZoneMembership(zone, layout)) continue;
                if (!zone.columns().contains(location.column())) continue;
                if (!zone.rackCodes().contains(location.rackCode().value())) continue;
                installedServerCounts[zoneIndex]++;
                String previousZone = zoneByServerLocation.putIfAbsent(location, zone.code());
                if (previousZone != null && !previousZone.equals(zone.code()))
                    errors.add("Server location " + describeLocation(location)
                            + " belongs to multiple cooling zones: " + previousZone + " and " + zone.code());
            }
        }
        for (int zoneIndex = 0; zoneIndex < cooling.zones().size(); zoneIndex++) {
            CoolingZoneConfigDefinition zone = cooling.zones().get(zoneIndex);
            if (!canValidateCoolingZoneMembership(zone, layout)) continue;
            if (installedServerCounts[zoneIndex] == 0)
                errors.add("Cooling zone " + zone.code() + " must contain at least one installed server");
        }
    }

    private static ServerRackReference resolveServerRackReferenceForCooling(ServerDefinition server, LayoutIndex layout) {
        if (isBlank(server.rackCode())) return null;
        if (!isBlank(server.column())) {
            RackDefinition rack = layout.racksByLocation().get(new RackKey(server.column(), server.rackCode()));
            if (rack == null) return null;
            return new ServerRackReference(server.column(), rack);
        }
        List<RackDefinition> racks = layout.racksByCode().get(server.rackCode());
        if (racks == null || racks.size() != 1) return null;
        RackDefinition rack = racks.getFirst();
        return new ServerRackReference(rack.column(), rack);
    }

    private static boolean canValidateCoolingZoneMembership(CoolingZoneConfigDefinition zone, LayoutIndex layout) {
        if (zone == null || isBlank(zone.code()) || zone.columns() == null || zone.columns().isEmpty() || zone.rackCodes() == null || zone.rackCodes().isEmpty())
            return false;
        Set<String> columns = new HashSet<>();
        Set<String> rackCodes = new HashSet<>();
        for (String column : zone.columns())
            if (isBlank(column) || !columns.add(column) || !layout.columns().contains(column)) return false;
        for (String rackCode : zone.rackCodes())
            if (isBlank(rackCode) || !rackCodes.add(rackCode)) return false;
        for (String column : zone.columns())
            for (String rackCode : zone.rackCodes())
                if (!layout.racksByLocation().containsKey(new RackKey(column, rackCode))) return false;
        return true;
    }

    private static void validateUtilizationHealthThreshold(HealthThresholdDefinition threshold, List<String> errors) {
        String context = "Health config utilization";
        validateHealthThreshold(threshold, context, errors);
        if (Double.isFinite(threshold.alertAtOrAbove()) && (threshold.alertAtOrAbove() < 0.0 || threshold.alertAtOrAbove() > 1.0))
            errors.add(context + " must have alertAtOrAbove within [0, 1]");
        if (Double.isFinite(threshold.clearAtOrBelow()) && (threshold.clearAtOrBelow() < 0.0 || threshold.clearAtOrBelow() > 1.0))
            errors.add(context + " must have clearAtOrBelow within [0, 1]");
    }

    private static void validateTemperatureHealthThreshold(HealthThresholdDefinition threshold, List<String> errors) {
        validateHealthThreshold(threshold, "Health config temperatureCelsius", errors);
    }

    private static void validateHealthThreshold(HealthThresholdDefinition threshold, String context, List<String> errors) {
        boolean alertFinite = Double.isFinite(threshold.alertAtOrAbove());
        boolean clearFinite = Double.isFinite(threshold.clearAtOrBelow());
        if (!alertFinite) errors.add(context + " must have finite alertAtOrAbove");
        if (!clearFinite) errors.add(context + " must have finite clearAtOrBelow");
        if (alertFinite && clearFinite && threshold.clearAtOrBelow() >= threshold.alertAtOrAbove())
            errors.add(context + " must have clearAtOrBelow < alertAtOrAbove");
    }
}

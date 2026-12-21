package com.cpz.sim.datacenter.snapshot;

import com.cpz.sim.datacenter.model.RackLocation;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.stream.Collectors;

/**
 * Immutable operational view of the datacenter for one simulation tick.
 *
 * <p>The snapshot contains operational aggregates by rack, by column and for
 * the complete datacenter. Temperature and utilization averages include online
 * servers only.</p>
 *
 * <p>Cooling power represents the electrical power consumed by enabled
 * cooling units. Cooling power, total facility power and PUE are represented
 * by {@link Double#NaN} until a cooling system is available.</p>
 *
 * <p>Electrical figures must agree per origin, not only in aggregate. Every
 * cooling capture present in this snapshot is contrasted with the origin that
 * reports it: against its own field of {@link FacilityEnergySnapshot} when the
 * breakdown exists, and otherwise against {@code coolingPowerWatts}, whose
 * whole value the captures must explain only when both origins are present.
 * A capture that is absent states nothing about its origin and is never read as
 * zero watts, so historical views built with partial detail stay valid. Watts
 * are never derived from heat extraction, and accumulated Wh are never rebuilt
 * from the power of a single instant.</p>
 *
 * @author CPZ
 */
public record DatacenterOperationalSnapshot(
        long tickIndex,
        double elapsedSeconds,
        Map<RackLocation, RackOperationalSnapshot> racks,
        Map<String, ColumnOperationalSnapshot> columns,
        Map<String, ServerGroupOperationalSnapshot> serverGroups,
        double averageOnlineServerTemperatureCelsius,
        Optional<RackLocation> hottestRackLocation,
        double hottestRackAverageTemperatureCelsius,
        double totalItUtilization,
        double idleItPowerWatts,
        double maxItPowerWatts,
        double currentItPowerWatts,
        double coolingPowerWatts,
        double totalFacilityPowerWatts,
        double pue,
        Optional<RoomAirTemperatureSnapshot> roomAirSnapshot,
        Optional<RackCoolingSnapshot> rackCoolingSnapshot,
        Optional<FacilityEnergySnapshot> facilityEnergySnapshot,
        Optional<CoolingSnapshot> roomCoolingSnapshot
) {

    private static final double POWER_EPSILON = 1.0e-9;
    private static final double ROOM_INFLUENCE_WEIGHT_TOLERANCE = 1.0e-9;

    public DatacenterOperationalSnapshot {
        Objects.requireNonNull(roomAirSnapshot, "roomAirSnapshot must not be null");
        Objects.requireNonNull(rackCoolingSnapshot, "rackCoolingSnapshot must not be null");
        Objects.requireNonNull(facilityEnergySnapshot, "facilityEnergySnapshot must not be null");
        Objects.requireNonNull(roomCoolingSnapshot, "roomCoolingSnapshot must not be null");
        roomCoolingSnapshot.ifPresent(room -> {
            if (room.tickIndex() != tickIndex)
                throw new IllegalArgumentException("room cooling must represent the same tick");
            rackCoolingSnapshot.ifPresent(rack -> {
                var roomCodes = room.units().stream().map(CoolingUnitSnapshot::unitCode).collect(Collectors.toSet());
                for (var unit : rack.units()) {
                    if (roomCodes.contains(unit.unitCode()))
                        throw new IllegalArgumentException("cooling unit appears in both room and rack captures: " + unit.unitCode());
                }
            });
        });
        rackCoolingSnapshot.ifPresent(rack -> {
            if (rack.tickIndex() != tickIndex || Double.compare(rack.elapsedSeconds(), elapsedSeconds) != 0)
                throw new IllegalArgumentException("rack cooling must represent the same tick and elapsed time");
            if (roomAirSnapshot.isEmpty()) throw new IllegalArgumentException("local rack air requires room air capture");
        });
        facilityEnergySnapshot.ifPresent(energy -> {
            if (energy.tickIndex() != tickIndex || Double.compare(energy.elapsedSeconds(), elapsedSeconds) != 0)
                throw new IllegalArgumentException("facility energy must represent the same tick and elapsed time");
            if (!nearlyEqual(energy.currentItPowerWatts(), currentItPowerWatts)
                    || !nearlyEqual(energy.coolingPowerWatts(), coolingPowerWatts))
                throw new IllegalArgumentException("facility energy power must match operational power");
        });
        roomAirSnapshot.ifPresent(air -> {
            if (air.tickIndex() != tickIndex || Double.compare(air.elapsedSeconds(), elapsedSeconds) != 0)
                throw new IllegalArgumentException("room air must represent the same tick and elapsed time");
        });
        if (tickIndex < 0L) throw new IllegalArgumentException("tickIndex must be >= 0");
        if (!Double.isFinite(elapsedSeconds) || elapsedSeconds < 0.0)
            throw new IllegalArgumentException("elapsedSeconds must be finite and >= 0");
        Objects.requireNonNull(racks, "racks must not be null");
        for (Map.Entry<RackLocation, RackOperationalSnapshot> entry : racks.entrySet()) {
            RackLocation location = Objects.requireNonNull(entry.getKey(), "rack location must not be null");
            RackOperationalSnapshot rackSnapshot = Objects.requireNonNull(entry.getValue(), "rack snapshot must not be null");
            if (!location.equals(rackSnapshot.location()))
                throw new IllegalArgumentException("Rack map key does not match snapshot location: " + location);
        }
        if (rackCoolingSnapshot.isPresent())
            for (var unit : rackCoolingSnapshot.orElseThrow().units())
                if (!racks.containsKey(unit.rackLocation()))
                    throw new IllegalArgumentException("rack cooling location is missing from operational racks");
        racks = Map.copyOf(racks);
        Objects.requireNonNull(columns, "columns must not be null");
        for (Map.Entry<String, ColumnOperationalSnapshot> entry : columns.entrySet()) {
            String columnCode = Objects.requireNonNull(entry.getKey(), "column code must not be null");
            ColumnOperationalSnapshot columnSnapshot = Objects.requireNonNull(entry.getValue(), "column snapshot must not be null");
            if (!columnCode.equals(columnSnapshot.columnCode()))
                throw new IllegalArgumentException("Column map key does not match snapshot code: " + columnCode);
        }
        columns = Map.copyOf(columns);
        Objects.requireNonNull(serverGroups, "serverGroups must not be null");
        for (Map.Entry<String, ServerGroupOperationalSnapshot> entry : serverGroups.entrySet()) {
            String groupCode = Objects.requireNonNull(entry.getKey(), "server group code must not be null");
            ServerGroupOperationalSnapshot groupSnapshot = Objects.requireNonNull(entry.getValue(), "server group snapshot must not be null");
            if (!groupCode.equals(groupSnapshot.groupCode()))
                throw new IllegalArgumentException("Server group map key does not match snapshot code: " + groupCode);
        }
        serverGroups = Map.copyOf(serverGroups);
        if (!Double.isFinite(averageOnlineServerTemperatureCelsius)) throw new IllegalArgumentException("averageOnlineServerTemperatureCelsius must be finite");
        Objects.requireNonNull(hottestRackLocation, "hottestRackLocation must not be null");
        if (hottestRackLocation.isPresent()) {
            RackLocation location = hottestRackLocation.orElseThrow();
            RackOperationalSnapshot rackSnapshot = racks.get(location);
            if (rackSnapshot == null) throw new IllegalArgumentException("Hottest rack location does not exist in racks: " + location);
            if (!rackSnapshot.hasOnlineServers()) throw new IllegalArgumentException("Hottest rack must contain online servers");
            if (!Double.isFinite(hottestRackAverageTemperatureCelsius))
                throw new IllegalArgumentException("hottestRackAverageTemperatureCelsius must be finite when a hottest rack exists");
        } else if (!Double.isNaN(hottestRackAverageTemperatureCelsius))
            throw new IllegalArgumentException("hottestRackAverageTemperatureCelsius must be NaN when there is no hottest rack");
        int onlineServerCount = racks.values().stream().mapToInt(RackOperationalSnapshot::onlineServerCount).sum();
        if (onlineServerCount == 0) {
            if (!Double.isNaN(totalItUtilization))
                throw new IllegalArgumentException("totalItUtilization must be NaN when there are no online servers");
            if (hottestRackLocation.isPresent())
                throw new IllegalArgumentException("hottestRackLocation must be empty when there are no online servers");
        } else {
            if (!Double.isFinite(totalItUtilization) || totalItUtilization < 0.0 || totalItUtilization > 1.0)
                throw new IllegalArgumentException("totalItUtilization must be finite and between 0 and 1");
            if (hottestRackLocation.isEmpty())
                throw new IllegalArgumentException("hottestRackLocation must be present when online servers exist");
        }
        requireFiniteAndNonNegative(idleItPowerWatts, "idleItPowerWatts");
        requireFiniteAndNonNegative(maxItPowerWatts, "maxItPowerWatts");
        requireFiniteAndNonNegative(currentItPowerWatts, "currentItPowerWatts");
        if (idleItPowerWatts > maxItPowerWatts) throw new IllegalArgumentException("idleItPowerWatts must not exceed maxItPowerWatts");
        if (currentItPowerWatts > maxItPowerWatts) throw new IllegalArgumentException("currentItPowerWatts must not exceed maxItPowerWatts");
        validateFacilityPower(
                currentItPowerWatts,
                coolingPowerWatts,
                totalFacilityPowerWatts,
                pue
        );
        validateCoolingPowerOrigins(
                roomCoolingSnapshot,
                rackCoolingSnapshot,
                facilityEnergySnapshot,
                coolingPowerWatts
        );
    }

    /** Preserves the constructor used before room cooling was retained in this snapshot. */
    public DatacenterOperationalSnapshot(long tickIndex, double elapsedSeconds,
            Map<RackLocation, RackOperationalSnapshot> racks, Map<String, ColumnOperationalSnapshot> columns,
            Map<String, ServerGroupOperationalSnapshot> serverGroups, double averageOnlineServerTemperatureCelsius,
            Optional<RackLocation> hottestRackLocation, double hottestRackAverageTemperatureCelsius,
            double totalItUtilization, double idleItPowerWatts, double maxItPowerWatts, double currentItPowerWatts,
            double coolingPowerWatts, double totalFacilityPowerWatts, double pue,
            Optional<RoomAirTemperatureSnapshot> roomAirSnapshot, Optional<RackCoolingSnapshot> rackCoolingSnapshot,
            Optional<FacilityEnergySnapshot> facilityEnergySnapshot) {
        this(tickIndex, elapsedSeconds, racks, columns, serverGroups, averageOnlineServerTemperatureCelsius,
                hottestRackLocation, hottestRackAverageTemperatureCelsius, totalItUtilization, idleItPowerWatts,
                maxItPowerWatts, currentItPowerWatts, coolingPowerWatts, totalFacilityPowerWatts, pue,
                roomAirSnapshot, rackCoolingSnapshot, facilityEnergySnapshot, Optional.empty());
    }

    /** Attaches the room cooling capture to an operational view built through an older constructor. */
    public DatacenterOperationalSnapshot(DatacenterOperationalSnapshot source, CoolingSnapshot roomCoolingSnapshot) {
        this(source.tickIndex(), source.elapsedSeconds(), source.racks(), source.columns(), source.serverGroups(),
                source.averageOnlineServerTemperatureCelsius(), source.hottestRackLocation(),
                source.hottestRackAverageTemperatureCelsius(), source.totalItUtilization(), source.idleItPowerWatts(),
                source.maxItPowerWatts(), source.currentItPowerWatts(), source.coolingPowerWatts(),
                source.totalFacilityPowerWatts(), source.pue(), source.roomAirSnapshot(), source.rackCoolingSnapshot(),
                source.facilityEnergySnapshot(), Optional.of(roomCoolingSnapshot));
    }

    /** Preserves the constructor introduced with independent room-air snapshots. */
    public DatacenterOperationalSnapshot(long tickIndex, double elapsedSeconds,
            Map<RackLocation, RackOperationalSnapshot> racks, Map<String, ColumnOperationalSnapshot> columns,
            Map<String, ServerGroupOperationalSnapshot> serverGroups, double averageOnlineServerTemperatureCelsius,
            Optional<RackLocation> hottestRackLocation, double hottestRackAverageTemperatureCelsius,
            double totalItUtilization, double idleItPowerWatts, double maxItPowerWatts, double currentItPowerWatts,
            double coolingPowerWatts, double totalFacilityPowerWatts, double pue,
            Optional<RoomAirTemperatureSnapshot> roomAirSnapshot) {
        this(tickIndex, elapsedSeconds, racks, columns, serverGroups, averageOnlineServerTemperatureCelsius,
                hottestRackLocation, hottestRackAverageTemperatureCelsius, totalItUtilization, idleItPowerWatts,
                maxItPowerWatts, currentItPowerWatts, coolingPowerWatts, totalFacilityPowerWatts, pue,
                roomAirSnapshot, Optional.empty(), Optional.empty());
    }

    public double consumedCoolingEnergyWh() {
        return facilityEnergySnapshot.map(FacilityEnergySnapshot::consumedCoolingEnergyWh).orElse(Double.NaN);
    }
    public double consumedFacilityEnergyWh() {
        return facilityEnergySnapshot.map(FacilityEnergySnapshot::consumedFacilityEnergyWh).orElse(Double.NaN);
    }

    /**
     * The thermal cooling capacity this tick used, and the capacity it had available.
     *
     * <p>Both are heat, in watts, and neither is electrical power. Room zones contribute the
     * capacity they used and the capacity allocated to them; dedicated rack units contribute the
     * heat they actually extracted and their enabled nominal capacity.
     *
     * <p>The two totals are published together because a caller that has to add capacity across
     * several captures needs them separately: the combined utilization of a group is the quotient
     * of the summed totals, which cannot be recovered from the individual quotients.
     *
     * @param usedWatts thermal capacity used at this tick, never negative
     * @param availableWatts thermal capacity available at this tick, never less than
     *        {@code usedWatts}
     *
     * @author CPZ
     */
    public record CoolingCapacityTotals(double usedWatts, double availableWatts) {

        /**
         * Creates a pair of thermal capacity totals.
         *
         * @throws IllegalArgumentException if either total is not finite, if {@code usedWatts} is
         *         negative, or if more capacity was used than was available
         */
        public CoolingCapacityTotals {
            if (!Double.isFinite(usedWatts) || !Double.isFinite(availableWatts))
                throw new IllegalArgumentException("cooling capacity totals must be finite: used="
                        + usedWatts + " W, available=" + availableWatts + " W");
            if (usedWatts < 0.0)
                throw new IllegalArgumentException("usedWatts must not be negative: " + usedWatts + " W");
            if (usedWatts > availableWatts)
                throw new IllegalArgumentException("usedWatts must not exceed availableWatts: used="
                        + usedWatts + " W, available=" + availableWatts + " W");
        }

        /**
         * Returns the fraction of the available capacity that was used.
         *
         * @return a fraction in {@code [0.0, 1.0]}; zero available capacity returns {@code 0.0}
         */
        public double utilization() {
            return availableWatts == 0.0 ? 0.0 : usedWatts / availableWatts;
        }
    }

    /**
     * Returns the thermal cooling capacity used and available at this tick.
     *
     * @return both totals, or empty when both cooling captures are absent. A capture with zero
     *         available capacity still returns totals, both of them zero.
     * @throws IllegalStateException if the captured capacity totals are non-finite or inconsistent
     */
    public Optional<CoolingCapacityTotals> coolingCapacityTotals() {
        if (roomCoolingSnapshot.isEmpty() && rackCoolingSnapshot.isEmpty()) return Optional.empty();

        var zones = roomCoolingSnapshot.map(CoolingSnapshot::zones).orElseGet(List::of);
        double usedWatts = zones.stream().mapToDouble(CoolingZoneSnapshot::usedCoolingCapacityWatts).sum()
                + rackCoolingSnapshot.map(RackCoolingSnapshot::totalActualCoolingPowerWatts).orElse(0.0);
        double availableWatts = roomCoolingSnapshot.map(DatacenterOperationalSnapshot::roomAvailableCoolingCapacityWatts)
                .orElse(0.0)
                + rackCoolingSnapshot.map(rack -> rack.units().stream()
                        .mapToDouble(unit -> unit.equipment().currentCoolingPowerWatts()).sum()).orElse(0.0);
        if (!Double.isFinite(usedWatts) || !Double.isFinite(availableWatts) || usedWatts > availableWatts)
            throw new IllegalStateException("global cooling capacity totals must be finite and used capacity cannot exceed available capacity");
        return Optional.of(new CoolingCapacityTotals(usedWatts, availableWatts));
    }

    /**
     * Returns the fraction of available thermal cooling capacity used at this tick.
     * Room zones contribute their used and allocated capacity. Dedicated rack units
     * contribute their actual heat extraction and enabled nominal capacity.
     *
     * <p>This is {@link CoolingCapacityTotals#utilization()} of {@link #coolingCapacityTotals()},
     * computed from the very same totals and in the very same order.
     *
     * @return a fraction in {@code [0.0, 1.0]}, or empty when both cooling captures are absent.
     *         A capture with zero available capacity returns {@code 0.0}.
     * @throws IllegalStateException if the captured capacity totals are non-finite or inconsistent
     */
    public OptionalDouble globalCoolingCapacityUtilization() {
        Optional<CoolingCapacityTotals> totals = coolingCapacityTotals();
        if (totals.isEmpty()) return OptionalDouble.empty();
        return OptionalDouble.of(totals.orElseThrow().utilization());
    }

    private static double roomAvailableCoolingCapacityWatts(CoolingSnapshot room) {
        double allocatedWatts = room.zones().stream().mapToDouble(CoolingZoneSnapshot::availableCoolingCapacityWatts).sum();
        double enabledWatts = room.units().stream().mapToDouble(CoolingUnitSnapshot::currentCoolingPowerWatts).sum();
        // The room model accepts influence weights summing to one within this tolerance.
        if (!Double.isFinite(enabledWatts) || allocatedWatts - enabledWatts > enabledWatts * ROOM_INFLUENCE_WEIGHT_TOLERANCE)
            throw new IllegalStateException("room zone allocation exceeds enabled room cooling capacity or is non-finite");
        return allocatedWatts;
    }

    /** Preserves the constructor used before independent room-air snapshots. */
    public DatacenterOperationalSnapshot(
            long tickIndex, double elapsedSeconds,
            Map<RackLocation, RackOperationalSnapshot> racks,
            Map<String, ColumnOperationalSnapshot> columns,
            Map<String, ServerGroupOperationalSnapshot> serverGroups,
            double averageOnlineServerTemperatureCelsius, Optional<RackLocation> hottestRackLocation,
            double hottestRackAverageTemperatureCelsius, double totalItUtilization,
            double idleItPowerWatts, double maxItPowerWatts, double currentItPowerWatts,
            double coolingPowerWatts, double totalFacilityPowerWatts, double pue
    ) {
        this(tickIndex, elapsedSeconds, racks, columns, serverGroups, averageOnlineServerTemperatureCelsius,
                hottestRackLocation, hottestRackAverageTemperatureCelsius, totalItUtilization,
                idleItPowerWatts, maxItPowerWatts, currentItPowerWatts, coolingPowerWatts,
                totalFacilityPowerWatts, pue, Optional.empty());
    }

    /** Simulated mixed-room air temperature, or NaN when no air model participates. */
    public double roomAirTemperatureCelsius() {
        return roomAirSnapshot.map(RoomAirTemperatureSnapshot::temperatureCelsius).orElse(Double.NaN);
    }

    public DatacenterOperationalSnapshot(
            long tickIndex,
            double elapsedSeconds,
            Map<RackLocation, RackOperationalSnapshot> racks,
            Map<String, ColumnOperationalSnapshot> columns,
            double averageOnlineServerTemperatureCelsius,
            Optional<RackLocation> hottestRackLocation,
            double hottestRackAverageTemperatureCelsius,
            double totalItUtilization,
            double idleItPowerWatts,
            double maxItPowerWatts,
            double currentItPowerWatts,
            double coolingPowerWatts,
            double totalFacilityPowerWatts,
            double pue
    ) {
        this(
                tickIndex,
                elapsedSeconds,
                racks,
                columns,
                Map.of(),
                averageOnlineServerTemperatureCelsius,
                hottestRackLocation,
                hottestRackAverageTemperatureCelsius,
                totalItUtilization,
                idleItPowerWatts,
                maxItPowerWatts,
                currentItPowerWatts,
                coolingPowerWatts,
                totalFacilityPowerWatts,
                pue
        );
    }

    /**
     * @deprecated This name is misleading: it returns the online-server
     * temperature aggregate, not room air. Use
     * {@link #averageOnlineServerTemperatureCelsius()} or
     * {@link #roomAirTemperatureCelsius()} as appropriate.
     */
    @Deprecated(since = "0.1.0-alpha.1", forRemoval = false)
    public double roomTemperatureCelsius() {
        return averageOnlineServerTemperatureCelsius;
    }

    public Optional<RackOperationalSnapshot> findRack(RackLocation location) {
        Objects.requireNonNull(location, "location must not be null");
        return Optional.ofNullable(racks.get(location));
    }

    public RackOperationalSnapshot getRack(RackLocation location) {
        return findRack(location).orElseThrow(() -> new IllegalArgumentException("No operational snapshot for rack: " + location));
    }

    public Optional<ColumnOperationalSnapshot> findColumn(String columnCode) {
        Objects.requireNonNull(columnCode, "columnCode must not be null");
        return Optional.ofNullable(columns.get(columnCode));
    }

    public ColumnOperationalSnapshot getColumn(String columnCode) {
        return findColumn(columnCode).orElseThrow(() -> new IllegalArgumentException("No operational snapshot for column: " + columnCode));
    }

    public Optional<ServerGroupOperationalSnapshot> findServerGroup(String groupCode) {
        Objects.requireNonNull(groupCode, "groupCode must not be null");
        return Optional.ofNullable(serverGroups.get(groupCode));
    }

    public ServerGroupOperationalSnapshot getServerGroup(String groupCode) {
        return findServerGroup(groupCode).orElseThrow(() -> new IllegalArgumentException("No operational snapshot for server group: " + groupCode));
    }

    public int serverGroupCount() {
        return serverGroups.size();
    }

    public int rackCount() {
        return racks.size();
    }

    public int columnCount() {
        return columns.size();
    }

    public boolean hasOnlineServers() {
        return racks.values().stream().anyMatch(RackOperationalSnapshot::hasOnlineServers);
    }

    public boolean hasCoolingData() {
        return !Double.isNaN(coolingPowerWatts);
    }

    public boolean hasFacilityPowerData() {
        return !Double.isNaN(totalFacilityPowerWatts);
    }

    public boolean hasPue() {
        return !Double.isNaN(pue);
    }

    private static void requireFiniteAndNonNegative(double value, String fieldName) {
        if (!Double.isFinite(value) || value < 0.0) throw new IllegalArgumentException(fieldName + " must be finite and >= 0");
    }

    private static void validateFacilityPower(
            double currentItPowerWatts,
            double coolingPowerWatts,
            double totalFacilityPowerWatts,
            double pue
    ) {
        boolean hasCoolingPower = !Double.isNaN(coolingPowerWatts);
        boolean hasTotalFacilityPower = !Double.isNaN(totalFacilityPowerWatts);
        boolean hasPue = !Double.isNaN(pue);
        if (!hasCoolingPower && !hasTotalFacilityPower && !hasPue) return;
        if (!hasCoolingPower || !hasTotalFacilityPower)
            throw new IllegalArgumentException("coolingPowerWatts and totalFacilityPowerWatts must both be available when cooling data exists");
        requireFiniteAndNonNegative(coolingPowerWatts, "coolingPowerWatts");
        requireFiniteAndNonNegative(totalFacilityPowerWatts, "totalFacilityPowerWatts");
        double expectedTotalFacilityPowerWatts = currentItPowerWatts + coolingPowerWatts;
        if (!nearlyEqual(totalFacilityPowerWatts, expectedTotalFacilityPowerWatts))
            throw new IllegalArgumentException("totalFacilityPowerWatts must equal currentItPowerWatts plus coolingPowerWatts");
        if (currentItPowerWatts == 0.0) {
            if (hasPue) throw new IllegalArgumentException("pue must be NaN when currentItPowerWatts is zero");
            return;
        }
        if (!hasPue) throw new IllegalArgumentException("pue must be available when currentItPowerWatts is greater than zero and cooling data exists");
        if (!Double.isFinite(pue) || pue < 1.0)
            throw new IllegalArgumentException("pue must be finite and greater than or equal to 1.0");
        double expectedPue = totalFacilityPowerWatts / currentItPowerWatts;
        if (!nearlyEqual(pue, expectedPue))
            throw new IllegalArgumentException("pue must equal totalFacilityPowerWatts divided by currentItPowerWatts");
    }

    /**
     * Cross-checks the electrical power of every available cooling capture with
     * the origin that reports it.
     *
     * <p>With a {@link FacilityEnergySnapshot} each present capture is compared
     * with its own field, so a breakdown that merely adds up to the right
     * aggregate is rejected. Without one, the captures are contrasted with the
     * operational cooling total: their sum must match it when both origins are
     * captured, and a single capture may never exceed it.</p>
     *
     * <p>An absent capture states nothing about its origin and is never read as
     * zero watts, which keeps historical views with partial detail valid. A
     * cooling total of {@link Double#NaN} offers nothing to contrast.</p>
     *
     * @param roomCoolingSnapshot room cooling capture of this tick, if any
     * @param rackCoolingSnapshot rack cooling capture of this tick, if any
     * @param facilityEnergySnapshot electrical ledger of this tick, if any
     * @param coolingPowerWatts aggregate cooling power of this snapshot
     *
     * @throws IllegalArgumentException if a capture contradicts its origin
     */
    private static void validateCoolingPowerOrigins(
            Optional<CoolingSnapshot> roomCoolingSnapshot,
            Optional<RackCoolingSnapshot> rackCoolingSnapshot,
            Optional<FacilityEnergySnapshot> facilityEnergySnapshot,
            double coolingPowerWatts
    ) {
        boolean hasRoomCapture = roomCoolingSnapshot.isPresent();
        boolean hasRackCapture = rackCoolingSnapshot.isPresent();
        if (!hasRoomCapture && !hasRackCapture) return;
        double roomPowerWatts = roomCoolingSnapshot.map(CoolingSnapshot::totalElectricalPowerWatts).orElse(0.0);
        double rackPowerWatts = rackCoolingSnapshot.map(RackCoolingSnapshot::totalElectricalPowerWatts).orElse(0.0);
        if (facilityEnergySnapshot.isPresent()) {
            FacilityEnergySnapshot energy = facilityEnergySnapshot.orElseThrow();
            if (hasRoomCapture && !nearlyEqual(roomPowerWatts, energy.roomCoolingPowerWatts()))
                throw new IllegalArgumentException("room cooling capture power does not match the facility room origin: capture="
                        + roomPowerWatts + " W, facility=" + energy.roomCoolingPowerWatts() + " W");
            if (hasRackCapture && !nearlyEqual(rackPowerWatts, energy.rackCoolingPowerWatts()))
                throw new IllegalArgumentException("rack cooling capture power does not match the facility rack origin: capture="
                        + rackPowerWatts + " W, facility=" + energy.rackCoolingPowerWatts() + " W");
            return;
        }
        if (Double.isNaN(coolingPowerWatts)) return;
        if (hasRoomCapture && hasRackCapture) {
            if (!nearlyEqual(roomPowerWatts + rackPowerWatts, coolingPowerWatts))
                throw new IllegalArgumentException("room and rack cooling captures must add up to coolingPowerWatts: room="
                        + roomPowerWatts + " W, rack=" + rackPowerWatts + " W, total=" + coolingPowerWatts + " W");
            return;
        }
        String origin = hasRoomCapture ? "room" : "rack";
        double capturedPowerWatts = hasRoomCapture ? roomPowerWatts : rackPowerWatts;
        if (capturedPowerWatts - coolingPowerWatts > POWER_EPSILON)
            throw new IllegalArgumentException(origin + " cooling capture power exceeds coolingPowerWatts: capture="
                    + capturedPowerWatts + " W, total=" + coolingPowerWatts + " W");
    }

    private static boolean nearlyEqual(double left, double right) {
        return Math.abs(left - right) <= POWER_EPSILON;
    }
}

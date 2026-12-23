package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Objects;

/**
 * What one room measured on one confirmed tick, reduced to numbers.
 *
 * <p>A row is a <b>projection</b>, not a capture: it copies figures the room already published and
 * keeps nothing else. It holds no snapshot, no session, no model and no collection, so a window of
 * rows costs what its numbers cost and a room that is restarted or discarded takes nothing of its
 * rows with it.
 *
 * <h2>Absence</h2>
 * <p>Absence is {@code NaN} and is never zero. A room with every cooling unit disabled reports a
 * real {@code 0.0 W}; a room that captured no cooling at all reports {@code NaN}, which says the
 * information is missing. Absence propagates only to what depends on it: without a cooling capture
 * the facility total and the instantaneous PUE are absent too, while the IT powers stay reported.
 *
 * <h2>Field, origin, unit and presence</h2>
 * <table border="1">
 *   <caption>Where every figure comes from</caption>
 *   <tr><th>Field</th><th>Origin</th><th>Unit</th><th>Presence</th></tr>
 *   <tr><td>{@code roomCode}</td><td>the run identity, not the capture</td><td>-</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code tickIndex}</td><td>{@code DatacenterOperationalSnapshot.tickIndex()}</td>
 *       <td>ticks</td><td>always, {@code >= 1}</td></tr>
 *   <tr><td>{@code elapsedSeconds}</td><td>{@code DatacenterOperationalSnapshot.elapsedSeconds()}</td>
 *       <td>s</td><td>always</td></tr>
 *   <tr><td>{@code idleItPowerWatts}</td><td>{@code DatacenterOperationalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code maxItPowerWatts}</td><td>{@code DatacenterOperationalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code currentItPowerWatts}</td><td>{@code DatacenterOperationalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code coolingPowerWatts}</td><td>{@code DatacenterOperationalSnapshot}</td><td>W</td>
 *       <td>{@code NaN} with no cooling capture</td></tr>
 *   <tr><td>{@code totalFacilityPowerWatts}</td><td>{@code DatacenterOperationalSnapshot}</td>
 *       <td>W</td><td>with the cooling power</td></tr>
 *   <tr><td>{@code pue}</td><td>{@code DatacenterOperationalSnapshot.pue()}, by powers</td>
 *       <td>ratio</td><td>absent with no cooling power or zero IT power</td></tr>
 *   <tr><td>{@code consumedItEnergyWh}</td><td>{@code EnergyConsumptionSnapshot.consumedEnergyWh()}
 *       </td><td>Wh</td><td>always</td></tr>
 *   <tr><td>{@code ledgerConsumedItEnergyWh}</td><td>{@code FacilityEnergySnapshot
 *       .consumedItEnergyWh()}, the second IT integrator</td><td>Wh</td>
 *       <td>{@code NaN} with no facility ledger</td></tr>
 *   <tr><td>{@code consumedRoomCoolingEnergyWh}</td><td>{@code FacilityEnergySnapshot}</td>
 *       <td>Wh</td><td>{@code NaN} with no facility ledger</td></tr>
 *   <tr><td>{@code consumedRackCoolingEnergyWh}</td><td>{@code FacilityEnergySnapshot}</td>
 *       <td>Wh</td><td>{@code NaN} with no facility ledger</td></tr>
 *   <tr><td>{@code energyPue}</td><td>computed by energies over {@code consumedItEnergyWh}</td>
 *       <td>ratio</td><td>absent with no cooling energy or zero IT energy</td></tr>
 *   <tr><td>{@code installedServerCount}</td><td>sum of the racks</td><td>servers</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code onlineServerCount}</td><td>sum of the racks</td><td>servers</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code averageOnlineServerTemperatureCelsius}</td><td>{@code
 *       DatacenterOperationalSnapshot}, online-weighted</td><td>C</td>
 *       <td>{@code NaN} with nobody online</td></tr>
 *   <tr><td>{@code totalItUtilization}</td><td>{@code DatacenterOperationalSnapshot}</td><td>0-1</td>
 *       <td>{@code NaN} with nobody online</td></tr>
 *   <tr><td>{@code usedCoolingCapacityWatts}</td><td>{@code
 *       DatacenterOperationalSnapshot.coolingCapacityTotals()}</td><td>W</td>
 *       <td>{@code NaN} with no cooling capture</td></tr>
 *   <tr><td>{@code availableCoolingCapacityWatts}</td><td>the same totals</td><td>W</td>
 *       <td>with the used capacity</td></tr>
 *   <tr><td>{@code coolingCapacityUtilization}</td><td>used over available, zero when available is
 *       zero</td><td>0-1</td><td>with the used capacity</td></tr>
 *   <tr><td>{@code ambientTemperatureCelsius}</td><td>{@code TemperatureSnapshot}, the configured
 *       reference</td><td>C</td><td>always</td></tr>
 *   <tr><td>{@code roomAirTemperatureCelsius}</td><td>{@code RoomAirTemperatureSnapshot}, the air
 *       the room model solves</td><td>C</td><td>{@code NaN} with no room-air capture</td></tr>
 * </table>
 *
 * <h2>The two IT accumulators stay apart</h2>
 * <p>{@code consumedItEnergyWh} and {@code ledgerConsumedItEnergyWh} integrate the same delivered
 * server power through two independent systems and are two views of one quantity, never two
 * contributions: adding them double-counts IT. The row keeps both because they can diverge - one of
 * them may have been reset alone, or the ledger may not exist at all - and a series that merged them
 * could not show it afterwards.
 *
 * <h2>Two air temperatures, two meanings</h2>
 * <p>{@code ambientTemperatureCelsius} is the configured reference the thermal model works against.
 * {@code roomAirTemperatureCelsius} is the air the coupled room model actually solves, and it does
 * not exist without that model. Neither is a server temperature.
 *
 * @param roomCode                              which room measured this, from the run identity
 * @param tickIndex                             the confirmed tick, {@code >= 1}
 * @param elapsedSeconds                        simulated time at the end of that tick
 * @param idleItPowerWatts                      IT power with every server idle
 * @param maxItPowerWatts                       IT power with every server at its maximum
 * @param currentItPowerWatts                   IT power actually drawn
 * @param coolingPowerWatts                     electrical power of the cooling equipment
 * @param totalFacilityPowerWatts               IT plus cooling
 * @param pue                                   facility over IT, by powers
 * @param consumedItEnergyWh                    the tick-stage IT integrator
 * @param ledgerConsumedItEnergyWh              the coupled-ledger IT integrator
 * @param consumedRoomCoolingEnergyWh           room cooling electricity, accumulated
 * @param consumedRackCoolingEnergyWh           rack cooling electricity, accumulated
 * @param energyPue                             facility over IT, by energies
 * @param installedServerCount                  servers the room holds
 * @param onlineServerCount                     servers of those that are online
 * @param averageOnlineServerTemperatureCelsius online-weighted server temperature
 * @param totalItUtilization                    online-weighted utilization
 * @param usedCoolingCapacityWatts              cooling capacity in use
 * @param availableCoolingCapacityWatts         cooling capacity on offer
 * @param coolingCapacityUtilization            used over available
 * @param ambientTemperatureCelsius             the configured ambient reference
 * @param roomAirTemperatureCelsius             the solved room air
 */
record RoomOperationalRow(
        RoomCode roomCode,
        long tickIndex,
        double elapsedSeconds,
        double idleItPowerWatts,
        double maxItPowerWatts,
        double currentItPowerWatts,
        double coolingPowerWatts,
        double totalFacilityPowerWatts,
        double pue,
        double consumedItEnergyWh,
        double ledgerConsumedItEnergyWh,
        double consumedRoomCoolingEnergyWh,
        double consumedRackCoolingEnergyWh,
        double energyPue,
        long installedServerCount,
        long onlineServerCount,
        double averageOnlineServerTemperatureCelsius,
        double totalItUtilization,
        double usedCoolingCapacityWatts,
        double availableCoolingCapacityWatts,
        double coolingCapacityUtilization,
        double ambientTemperatureCelsius,
        double roomAirTemperatureCelsius
) {

    RoomOperationalRow {
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
        if (tickIndex < 1L)
            throw new IllegalArgumentException("a row describes a confirmed tick: expected an index of at"
                    + " least 1, found " + tickIndex);
        if (!Double.isFinite(elapsedSeconds) || elapsedSeconds < 0.0)
            throw new IllegalArgumentException("elapsedSeconds must be finite and >= 0: " + elapsedSeconds);
        requireReported(idleItPowerWatts, "idleItPowerWatts");
        requireReported(maxItPowerWatts, "maxItPowerWatts");
        requireReported(currentItPowerWatts, "currentItPowerWatts");
        requireReported(consumedItEnergyWh, "consumedItEnergyWh");
        if (idleItPowerWatts > maxItPowerWatts)
            throw new IllegalArgumentException("idleItPowerWatts must not exceed maxItPowerWatts: idle="
                    + idleItPowerWatts + " W, max=" + maxItPowerWatts + " W");
        if (currentItPowerWatts > maxItPowerWatts)
            throw new IllegalArgumentException("currentItPowerWatts must not exceed maxItPowerWatts:"
                    + " current=" + currentItPowerWatts + " W, max=" + maxItPowerWatts + " W");
        requireReportedOrAbsent(coolingPowerWatts, "coolingPowerWatts");
        requireReportedOrAbsent(totalFacilityPowerWatts, "totalFacilityPowerWatts");
        requireReportedOrAbsent(ledgerConsumedItEnergyWh, "ledgerConsumedItEnergyWh");
        requireReportedOrAbsent(consumedRoomCoolingEnergyWh, "consumedRoomCoolingEnergyWh");
        requireReportedOrAbsent(consumedRackCoolingEnergyWh, "consumedRackCoolingEnergyWh");
        requireTogether(coolingPowerWatts, "coolingPowerWatts",
                totalFacilityPowerWatts, "totalFacilityPowerWatts");
        requireTogether(consumedRoomCoolingEnergyWh, "consumedRoomCoolingEnergyWh",
                consumedRackCoolingEnergyWh, "consumedRackCoolingEnergyWh");
        requireTogether(consumedRoomCoolingEnergyWh, "consumedRoomCoolingEnergyWh",
                ledgerConsumedItEnergyWh, "ledgerConsumedItEnergyWh");
        requireRatio(pue, "pue", coolingPowerWatts, "coolingPowerWatts",
                currentItPowerWatts, "currentItPowerWatts");
        requireRatio(energyPue, "energyPue", consumedRoomCoolingEnergyWh, "the cooling energies",
                consumedItEnergyWh, "consumedItEnergyWh");
        if (installedServerCount < 0L)
            throw new IllegalArgumentException("installedServerCount must be >= 0: " + installedServerCount);
        if (onlineServerCount < 0L)
            throw new IllegalArgumentException("onlineServerCount must be >= 0: " + onlineServerCount);
        if (onlineServerCount > installedServerCount)
            throw new IllegalArgumentException("onlineServerCount must not exceed installedServerCount:"
                    + " online=" + onlineServerCount + ", installed=" + installedServerCount);
        requireOnlineBound(averageOnlineServerTemperatureCelsius,
                "averageOnlineServerTemperatureCelsius", onlineServerCount);
        requireOnlineBound(totalItUtilization, "totalItUtilization", onlineServerCount);
        if (onlineServerCount > 0L
                && (totalItUtilization < 0.0 || totalItUtilization > 1.0))
            throw new IllegalArgumentException("totalItUtilization must be between 0 and 1: "
                    + totalItUtilization);
        requireCapacity(usedCoolingCapacityWatts, availableCoolingCapacityWatts,
                coolingCapacityUtilization);
        if (!Double.isFinite(ambientTemperatureCelsius))
            throw new IllegalArgumentException("ambientTemperatureCelsius must be finite: "
                    + ambientTemperatureCelsius);
        if (!Double.isNaN(roomAirTemperatureCelsius) && !Double.isFinite(roomAirTemperatureCelsius))
            throw new IllegalArgumentException("roomAirTemperatureCelsius must be finite when it is"
                    + " present; absence is NaN: " + roomAirTemperatureCelsius);
    }

    private static void requireReported(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0)
            throw new IllegalArgumentException(name + " is reported on every route and must be finite"
                    + " and >= 0: " + value);
    }

    private static void requireReportedOrAbsent(double value, String name) {
        if (Double.isNaN(value)) return;
        if (!Double.isFinite(value) || value < 0.0)
            throw new IllegalArgumentException(name + " must be finite and >= 0 when it is present;"
                    + " absence is NaN: " + value);
    }

    private static void requireTogether(double left, String leftName, double right, String rightName) {
        if (Double.isNaN(left) != Double.isNaN(right))
            throw new IllegalArgumentException(leftName + " and " + rightName + " come from the same"
                    + " capture and must be present together or absent together: " + leftName + "="
                    + left + ", " + rightName + "=" + right);
    }

    private static void requireRatio(double ratio, String ratioName, double contribution,
            String contributionName, double base, String baseName) {
        boolean expected = !Double.isNaN(contribution) && base != 0.0;
        if (Double.isNaN(ratio)) {
            if (expected)
                throw new IllegalArgumentException(ratioName + " must be present when "
                        + contributionName + " is present and " + baseName + " is not zero");
            return;
        }
        if (Double.isNaN(contribution))
            throw new IllegalArgumentException(ratioName + " must be absent when " + contributionName
                    + " is absent: " + ratioName + "=" + ratio);
        if (base == 0.0)
            throw new IllegalArgumentException(ratioName + " must be absent when " + baseName
                    + " is zero: " + ratioName + "=" + ratio);
        if (!Double.isFinite(ratio) || ratio < 1.0)
            throw new IllegalArgumentException(ratioName + " must be finite and >= 1.0: " + ratio);
    }

    private static void requireOnlineBound(double value, String name, long onlineServerCount) {
        if (onlineServerCount == 0L) {
            if (!Double.isNaN(value))
                throw new IllegalArgumentException(name + " must be NaN when no server is online;"
                        + " the ambient fallback is not a server average: " + value);
            return;
        }
        if (!Double.isFinite(value))
            throw new IllegalArgumentException(name + " must be finite when a server is online: " + value);
    }

    private static void requireCapacity(double usedWatts, double availableWatts, double utilization) {
        boolean present = !Double.isNaN(usedWatts);
        if (!Double.isNaN(availableWatts) != present || !Double.isNaN(utilization) != present)
            throw new IllegalArgumentException("the three cooling capacity figures come from one capture"
                    + " and must be present together or absent together: used=" + usedWatts
                    + " W, available=" + availableWatts + " W, utilization=" + utilization);
        if (!present) return;
        if (!Double.isFinite(usedWatts) || usedWatts < 0.0)
            throw new IllegalArgumentException("usedCoolingCapacityWatts must be finite and >= 0: "
                    + usedWatts + " W");
        if (!Double.isFinite(availableWatts) || availableWatts < 0.0)
            throw new IllegalArgumentException("availableCoolingCapacityWatts must be finite and >= 0: "
                    + availableWatts + " W");
        if (usedWatts > availableWatts)
            throw new IllegalArgumentException("usedCoolingCapacityWatts must not exceed"
                    + " availableCoolingCapacityWatts: used=" + usedWatts + " W, available="
                    + availableWatts + " W");
        double expected = availableWatts == 0.0 ? 0.0 : usedWatts / availableWatts;
        if (Double.compare(utilization, expected) != 0)
            throw new IllegalArgumentException("coolingCapacityUtilization must equal used over"
                    + " available: expected " + expected + ", found " + utilization);
    }

    /**
     * @return how many servers the room holds that are not online
     */
    long offlineServerCount() {
        return installedServerCount - onlineServerCount;
    }

    /**
     * @return the cooling electricity the room accumulated over both origins, {@code NaN} when the
     *         facility ledger is absent. Rack cooling is counted once, here and nowhere else.
     */
    double consumedCoolingEnergyWh() {
        return consumedRoomCoolingEnergyWh + consumedRackCoolingEnergyWh;
    }

    /**
     * @return IT plus cooling electricity, accumulated, {@code NaN} when the ledger is absent. It is
     *         built on {@code consumedItEnergyWh}, the tick-stage integrator, so it never adds the
     *         two IT accumulators together.
     */
    double consumedFacilityEnergyWh() {
        return consumedItEnergyWh + consumedCoolingEnergyWh();
    }

    /**
     * @return whether the room published cooling power at all
     */
    boolean hasCoolingPower() {
        return !Double.isNaN(coolingPowerWatts);
    }

    /**
     * @return whether the room published a facility ledger, and with it its cooling energies and its
     *         second IT accumulator
     */
    boolean hasFacilityLedger() {
        return !Double.isNaN(ledgerConsumedItEnergyWh);
    }

    /**
     * @return whether the room published cooling capacity
     */
    boolean hasCoolingCapacity() {
        return !Double.isNaN(usedCoolingCapacityWatts);
    }

    /**
     * @return whether the room published the air its own model solves
     */
    boolean hasRoomAir() {
        return !Double.isNaN(roomAirTemperatureCelsius);
    }

    /**
     * @return whether any server of the room is online, which is what decides the online averages
     */
    boolean hasOnlineServers() {
        return onlineServerCount > 0L;
    }
}

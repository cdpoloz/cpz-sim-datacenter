package com.cpz.sim.datacenter.factory;

/**
 * What the whole site measured on one confirmed tick, reduced to numbers.
 *
 * <p>The site row is the flat form of {@link SiteOperationalSnapshot}: the same figures the site
 * already published when the tick was confirmed, with nothing added, nothing recomputed and no
 * reference to the captures they were aggregated from. Whatever the aggregators decided - which
 * sums are compensated, which average is weighted by online servers, when a figure is absent -
 * stands here unchanged, because a series that disagreed with the publication it copies would be
 * a second, quieter answer to the same question.
 *
 * <h2>Field, origin, unit and presence</h2>
 * <table border="1">
 *   <caption>Where every figure comes from</caption>
 *   <tr><th>Field</th><th>Origin</th><th>Unit</th><th>Presence</th></tr>
 *   <tr><td>{@code tickIndex}, {@code elapsedSeconds}</td><td>the confirmed site tick</td>
 *       <td>ticks, s</td><td>always</td></tr>
 *   <tr><td>{@code idleItPowerWatts}</td><td>{@code SiteElectricalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code maxItPowerWatts}</td><td>{@code SiteElectricalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code currentItPowerWatts}</td><td>{@code SiteElectricalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code coolingPowerWatts}</td><td>{@code SiteElectricalSnapshot}</td><td>W</td>
 *       <td>{@code NaN} unless every room reported it</td></tr>
 *   <tr><td>{@code totalFacilityPowerWatts}</td><td>{@code SiteElectricalSnapshot}</td><td>W</td>
 *       <td>with the cooling power</td></tr>
 *   <tr><td>{@code pue}</td><td>{@code SiteElectricalSnapshot}, by powers</td><td>ratio</td>
 *       <td>absent with no cooling power or zero IT power</td></tr>
 *   <tr><td>{@code consumedItEnergyWh}</td><td>{@code SiteElectricalSnapshot}, the tick-stage
 *       integrator of every room</td><td>Wh</td><td>always</td></tr>
 *   <tr><td>{@code consumedCoolingEnergyWh}</td><td>{@code SiteElectricalSnapshot}</td><td>Wh</td>
 *       <td>{@code NaN} unless every room reported it</td></tr>
 *   <tr><td>{@code consumedFacilityEnergyWh}</td><td>{@code SiteElectricalSnapshot}</td><td>Wh</td>
 *       <td>with the cooling energy</td></tr>
 *   <tr><td>{@code energyPue}</td><td>{@code SiteElectricalSnapshot}, by energies</td><td>ratio</td>
 *       <td>absent with no cooling energy or zero IT energy</td></tr>
 *   <tr><td>{@code installedServerCount}</td><td>{@code SiteServerSnapshot}</td><td>servers</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code onlineServerCount}</td><td>{@code SiteServerSnapshot}</td><td>servers</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code offlineServerCount}</td><td>{@code SiteServerSnapshot}</td><td>servers</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code averageOnlineServerTemperatureCelsius}</td><td>{@code SiteServerSnapshot},
 *       weighted by the online servers of each room</td><td>C</td>
 *       <td>{@code NaN} with nobody online anywhere</td></tr>
 *   <tr><td>{@code totalItUtilization}</td><td>{@code SiteServerSnapshot}, weighted the same way</td>
 *       <td>0-1</td><td>{@code NaN} with nobody online anywhere</td></tr>
 *   <tr><td>{@code usedCoolingCapacityWatts}</td><td>{@code SiteCoolingSnapshot}</td><td>W</td>
 *       <td>{@code NaN} unless every room captured cooling</td></tr>
 *   <tr><td>{@code availableCoolingCapacityWatts}</td><td>{@code SiteCoolingSnapshot}</td><td>W</td>
 *       <td>with the used capacity</td></tr>
 *   <tr><td>{@code coolingCapacityUtilization}</td><td>{@code SiteCoolingSnapshot}</td><td>0-1</td>
 *       <td>with the used capacity</td></tr>
 * </table>
 *
 * <h2>What the site deliberately does not have</h2>
 * <p>There is no site air temperature. Rooms solve their own air and the site never averages it:
 * mixing the air of rooms that do not share it would invent a reading nothing measures. Air stays
 * in {@link RoomOperationalRow}, one value per room.
 *
 * <p>There is no second IT accumulator either. The site aggregates the tick-stage integrator of
 * every room, and the coupled ledger stays per room, where it can still be compared against it.
 *
 * <h2>How absence spreads</h2>
 * <p>A figure is absent for the whole site as soon as <b>one</b> room does not report it: a sum over
 * rooms whose number of terms is unknown is not a total. The rooms that did report keep their
 * values in their own rows, so the site's absence never destroys them.
 *
 * @param tickIndex                             the confirmed tick, {@code >= 1}
 * @param elapsedSeconds                        simulated time at the end of that tick
 * @param idleItPowerWatts                      IT power with every server of the site idle
 * @param maxItPowerWatts                       IT power with every server at its maximum
 * @param currentItPowerWatts                   IT power actually drawn
 * @param coolingPowerWatts                     electrical power of the cooling equipment
 * @param totalFacilityPowerWatts               IT plus cooling
 * @param pue                                   facility over IT, by powers
 * @param consumedItEnergyWh                    IT electricity, accumulated
 * @param consumedCoolingEnergyWh               cooling electricity, accumulated, rack included once
 * @param consumedFacilityEnergyWh              IT plus cooling, accumulated
 * @param energyPue                             facility over IT, by energies
 * @param installedServerCount                  servers the site holds
 * @param onlineServerCount                     servers of those that are online
 * @param offlineServerCount                    the rest
 * @param averageOnlineServerTemperatureCelsius online-weighted server temperature over the site
 * @param totalItUtilization                    online-weighted utilization over the site
 * @param usedCoolingCapacityWatts              cooling capacity in use
 * @param availableCoolingCapacityWatts         cooling capacity on offer
 * @param coolingCapacityUtilization            used over available
 */
record SiteOperationalRow(
        long tickIndex,
        double elapsedSeconds,
        double idleItPowerWatts,
        double maxItPowerWatts,
        double currentItPowerWatts,
        double coolingPowerWatts,
        double totalFacilityPowerWatts,
        double pue,
        double consumedItEnergyWh,
        double consumedCoolingEnergyWh,
        double consumedFacilityEnergyWh,
        double energyPue,
        long installedServerCount,
        long onlineServerCount,
        long offlineServerCount,
        double averageOnlineServerTemperatureCelsius,
        double totalItUtilization,
        double usedCoolingCapacityWatts,
        double availableCoolingCapacityWatts,
        double coolingCapacityUtilization
) {

    SiteOperationalRow {
        if (tickIndex < 1L)
            throw new IllegalArgumentException("a row describes a confirmed tick: expected an index of at"
                    + " least 1, found " + tickIndex);
        if (!Double.isFinite(elapsedSeconds) || elapsedSeconds < 0.0)
            throw new IllegalArgumentException("elapsedSeconds must be finite and >= 0: " + elapsedSeconds);
        if (installedServerCount < 0L)
            throw new IllegalArgumentException("installedServerCount must be >= 0: " + installedServerCount);
        if (onlineServerCount < 0L)
            throw new IllegalArgumentException("onlineServerCount must be >= 0: " + onlineServerCount);
        if (onlineServerCount > installedServerCount)
            throw new IllegalArgumentException("onlineServerCount must not exceed installedServerCount:"
                    + " online=" + onlineServerCount + ", installed=" + installedServerCount);
        if (offlineServerCount != installedServerCount - onlineServerCount)
            throw new IllegalArgumentException("offlineServerCount must equal installedServerCount minus"
                    + " onlineServerCount: expected " + (installedServerCount - onlineServerCount)
                    + ", found " + offlineServerCount);
        if (onlineServerCount == 0L) {
            if (!Double.isNaN(averageOnlineServerTemperatureCelsius))
                throw new IllegalArgumentException("averageOnlineServerTemperatureCelsius must be NaN when"
                        + " no server of the site is online: " + averageOnlineServerTemperatureCelsius);
            if (!Double.isNaN(totalItUtilization))
                throw new IllegalArgumentException("totalItUtilization must be NaN when no server of the"
                        + " site is online: " + totalItUtilization);
        } else {
            if (!Double.isFinite(averageOnlineServerTemperatureCelsius))
                throw new IllegalArgumentException("averageOnlineServerTemperatureCelsius must be finite"
                        + " when a server is online: " + averageOnlineServerTemperatureCelsius);
            if (!Double.isFinite(totalItUtilization) || totalItUtilization < 0.0
                    || totalItUtilization > 1.0)
                throw new IllegalArgumentException("totalItUtilization must be finite and between 0 and 1: "
                        + totalItUtilization);
        }
    }

    /**
     * @return whether the site published cooling power, which needs every room to have published it
     */
    boolean hasCoolingPower() {
        return !Double.isNaN(coolingPowerWatts);
    }

    /**
     * @return whether the site published accumulated cooling energy
     */
    boolean hasCoolingEnergy() {
        return !Double.isNaN(consumedCoolingEnergyWh);
    }

    /**
     * @return whether the site published cooling capacity
     */
    boolean hasCoolingCapacity() {
        return !Double.isNaN(usedCoolingCapacityWatts);
    }

    /**
     * @return whether any server of the site is online
     */
    boolean hasOnlineServers() {
        return onlineServerCount > 0L;
    }
}

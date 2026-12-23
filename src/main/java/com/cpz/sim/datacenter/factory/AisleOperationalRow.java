package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;

import java.util.Objects;

/**
 * What one hot aisle of one room measured on one confirmed tick.
 *
 * <h2>Its key is a pair, never a code</h2>
 * <p>Aisle codes are <b>local to a room</b> and repeat across rooms as a matter of course: the
 * plain two-room scenario of this project has an {@code HA01}, an {@code HA02} and an {@code HA03}
 * in each of its rooms. The key of a row is therefore {@code (roomCode, aisleCode)} and the aisle
 * code alone is never a key anywhere in this package. This is the same collision that keeps
 * {@code HotAisleTemperatureHistory}, which is keyed by the bare code, from serving a site; that
 * history is untouched and still serves the single-room route it was written for.
 *
 * <h2>Field, origin, unit and presence</h2>
 * <table border="1">
 *   <caption>Where every figure comes from</caption>
 *   <tr><th>Field</th><th>Origin</th><th>Unit</th><th>Presence</th></tr>
 *   <tr><td>{@code roomCode}</td><td>the run identity</td><td>-</td><td>always</td></tr>
 *   <tr><td>{@code aisleCode}</td><td>the run identity, declared order</td><td>-</td>
 *       <td>always</td></tr>
 *   <tr><td>{@code installedServerCount}</td><td>{@code ServerGroupOperationalSnapshot}</td>
 *       <td>servers</td><td>always</td></tr>
 *   <tr><td>{@code onlineServerCount}</td><td>{@code ServerGroupOperationalSnapshot}</td>
 *       <td>servers</td><td>always</td></tr>
 *   <tr><td>{@code averageOnlineTemperatureCelsius}</td><td>{@code ServerGroupOperationalSnapshot},
 *       plain mean over the <b>online</b> servers of the aisle</td><td>C</td>
 *       <td>{@code NaN} with nobody online</td></tr>
 *   <tr><td>{@code maximumTemperatureCelsius}</td><td>{@code ServerGroupOperationalSnapshot}, max
 *       over every <b>installed</b> server, offline ones included</td><td>C</td>
 *       <td>{@code NaN} with no installed server</td></tr>
 *   <tr><td>{@code currentPowerWatts}</td><td>{@code ServerGroupOperationalSnapshot}</td><td>W</td>
 *       <td>always</td></tr>
 * </table>
 *
 * <h2>These are server temperatures, not air</h2>
 * <p>Both temperatures here are read off servers. The air of a room is a different quantity with a
 * different origin, it lives in {@link RoomOperationalRow}, and the two are never mixed: an aisle
 * has no air reading of its own anywhere in this model.
 *
 * <h2>Two counts, two populations</h2>
 * <p>The average covers the online servers and the maximum covers the installed ones. An aisle
 * whose servers are all offline still has a maximum temperature and no average; an aisle with no
 * server at all has neither.
 *
 * <p>A row carries no tick of its own. It is always reached through the {@link SiteSeriesPoint}
 * that holds it, and that point is what says which tick, which run and which instant.
 *
 * @param roomCode                        the room the aisle belongs to
 * @param aisleCode                       the aisle's code inside that room
 * @param installedServerCount            servers the aisle holds
 * @param onlineServerCount               servers of those that are online
 * @param averageOnlineTemperatureCelsius mean temperature of the online servers
 * @param maximumTemperatureCelsius       hottest installed server
 * @param currentPowerWatts               IT power the aisle draws
 */
record AisleOperationalRow(
        RoomCode roomCode,
        String aisleCode,
        int installedServerCount,
        int onlineServerCount,
        double averageOnlineTemperatureCelsius,
        double maximumTemperatureCelsius,
        double currentPowerWatts
) {

    AisleOperationalRow {
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
        Objects.requireNonNull(aisleCode, "aisleCode cannot be null");
        if (aisleCode.isBlank()) throw new IllegalArgumentException("aisleCode cannot be blank");
        if (installedServerCount < 0)
            throw new IllegalArgumentException("installedServerCount must be >= 0: "
                    + installedServerCount);
        if (onlineServerCount < 0)
            throw new IllegalArgumentException("onlineServerCount must be >= 0: " + onlineServerCount);
        if (onlineServerCount > installedServerCount)
            throw new IllegalArgumentException("onlineServerCount must not exceed installedServerCount:"
                    + " online=" + onlineServerCount + ", installed=" + installedServerCount);
        if (!Double.isFinite(currentPowerWatts) || currentPowerWatts < 0.0)
            throw new IllegalArgumentException("currentPowerWatts must be finite and >= 0: "
                    + currentPowerWatts);
        if (onlineServerCount == 0) {
            if (!Double.isNaN(averageOnlineTemperatureCelsius))
                throw new IllegalArgumentException("averageOnlineTemperatureCelsius must be NaN when no"
                        + " server of the aisle is online: " + averageOnlineTemperatureCelsius);
        } else if (!Double.isFinite(averageOnlineTemperatureCelsius))
            throw new IllegalArgumentException("averageOnlineTemperatureCelsius must be finite when a"
                    + " server is online: " + averageOnlineTemperatureCelsius);
        if (installedServerCount == 0) {
            if (!Double.isNaN(maximumTemperatureCelsius))
                throw new IllegalArgumentException("maximumTemperatureCelsius must be NaN when the aisle"
                        + " holds no server: " + maximumTemperatureCelsius);
        } else if (!Double.isFinite(maximumTemperatureCelsius))
            throw new IllegalArgumentException("maximumTemperatureCelsius must be finite when the aisle"
                    + " holds a server: " + maximumTemperatureCelsius);
    }

    /**
     * @return how many servers of the aisle are not online
     */
    int offlineServerCount() {
        return installedServerCount - onlineServerCount;
    }

    /**
     * @return whether any server of the aisle is online, which is what decides the average
     */
    boolean hasOnlineServers() {
        return onlineServerCount > 0;
    }

    /**
     * @return whether the aisle holds any server at all, which is what decides the maximum
     */
    boolean hasInstalledServers() {
        return installedServerCount > 0;
    }
}

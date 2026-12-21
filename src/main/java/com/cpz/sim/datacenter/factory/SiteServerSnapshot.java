package com.cpz.sim.datacenter.factory;

/**
 * Site-wide server population of one completed step: how many servers the site has, how many of
 * them are running, and the two averages the running ones support.
 *
 * <p>This is a value, not a calculation. {@link SiteServerAggregator} is the only thing that builds
 * one from the rooms of a step, and this record is the single gate the five figures pass through.
 *
 * <h2>Counting</h2>
 * <p>The three counters are {@code long} because a site adds up rooms that each count in
 * {@code int}, and they are related by one identity that always holds:
 * {@code offline == installed − online}. The record enforces it rather than deriving it, so a
 * caller that computed the three separately cannot publish a set that disagrees with itself.
 *
 * <h2>Averaging</h2>
 * <p>Both averages are weighted by the number of online servers of each room, which is the only
 * weight that makes them mean what they say: the average temperature of the site's online servers,
 * and the utilization of the site's online capacity. A room with nothing online carries no weight
 * at all and is left out before it can contribute anything.
 *
 * <p>With no online server anywhere, both averages are {@link Double#NaN} — there is nothing to
 * average, and that remains true of a site of a single room. This is deliberately <em>not</em> the
 * local convention: a room with nothing online reports its ambient air as its average server
 * temperature, which is a sensible thing for a room to say about itself and a meaningless thing to
 * mix into a site total. Ambient air is never aggregated here, and neither is any extreme: no
 * hottest rack, no maximum, no minimum.
 *
 * @param installedServerCount every server physically installed in the site
 * @param onlineServerCount installed servers whose health status is not offline
 * @param offlineServerCount the rest, always {@code installedServerCount − onlineServerCount}
 * @param averageOnlineServerTemperatureCelsius mean temperature of the online servers, weighted by
 *        room, or {@code NaN} when no server is online
 * @param totalItUtilization mean utilization of the online servers as a fraction in {@code [0, 1]},
 *        weighted by room, or {@code NaN} when no server is online
 *
 * @author CPZ
 */
record SiteServerSnapshot(
        long installedServerCount,
        long onlineServerCount,
        long offlineServerCount,
        double averageOnlineServerTemperatureCelsius,
        double totalItUtilization
) {

    /**
     * Validates one site-wide server population.
     *
     * <p>Checks run in this order, so the first failure is the most specific one that applies:</p>
     * <ol>
     *   <li>no counter is negative, and no more servers are online than are installed;</li>
     *   <li>the offline counter is exactly the difference, so the three agree with each other;</li>
     *   <li>with nothing online, both averages are absent — a site that reported a temperature for
     *       servers that are not running would be reporting something else, most likely air;</li>
     *   <li>with something online, both averages are present, the temperature is finite, and the
     *       utilization is a fraction between {@code 0} and {@code 1} inclusive.</li>
     * </ol>
     *
     * @throws IllegalArgumentException if a counter is negative or incoherent, or if an average
     *         does not match what the counters say about it
     */
    SiteServerSnapshot {
        if (installedServerCount < 0L)
            throw new IllegalArgumentException("installedServerCount must be >= 0: " + installedServerCount);
        if (onlineServerCount < 0L)
            throw new IllegalArgumentException("onlineServerCount must be >= 0: " + onlineServerCount);
        if (onlineServerCount > installedServerCount)
            throw new IllegalArgumentException("onlineServerCount must not exceed installedServerCount: online="
                    + onlineServerCount + ", installed=" + installedServerCount);
        if (offlineServerCount != installedServerCount - onlineServerCount)
            throw new IllegalArgumentException("offlineServerCount must equal installedServerCount minus"
                    + " onlineServerCount: expected " + (installedServerCount - onlineServerCount)
                    + ", found " + offlineServerCount);
        if (onlineServerCount == 0L) {
            if (!Double.isNaN(averageOnlineServerTemperatureCelsius))
                throw new IllegalArgumentException("averageOnlineServerTemperatureCelsius must be NaN when"
                        + " no server is online: " + averageOnlineServerTemperatureCelsius);
            if (!Double.isNaN(totalItUtilization))
                throw new IllegalArgumentException("totalItUtilization must be NaN when no server is online: "
                        + totalItUtilization);
        } else {
            if (!Double.isFinite(averageOnlineServerTemperatureCelsius))
                throw new IllegalArgumentException("averageOnlineServerTemperatureCelsius must be finite when"
                        + " a server is online; an infinity means the weighted sum overflowed: "
                        + averageOnlineServerTemperatureCelsius);
            if (!Double.isFinite(totalItUtilization) || totalItUtilization < 0.0 || totalItUtilization > 1.0)
                throw new IllegalArgumentException("totalItUtilization must be finite and between 0 and 1: "
                        + totalItUtilization);
        }
    }

    /** Returns whether any server of the site is online, and therefore whether the averages exist. */
    boolean hasOnlineServers() {
        return onlineServerCount > 0L;
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.ServerGroupOperationalSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Turns the server groups of one room capture into the rows of its hot aisles.
 *
 * <h2>How a group becomes an aisle, and when it does not</h2>
 * <p>A server group is an <b>application-defined selection</b>. The backend gives it no physical
 * meaning on purpose, and a consumer may use groups for zones, clusters or anything else. The
 * multi-room route happens to build one group per entry of {@code layout.hotAisles}, with the
 * aisle's code and the servers of the columns it names, so in that route every group is an aisle -
 * but that is a property of the route and not of the type.
 *
 * <p>This projection therefore never assumes it. It takes the aisles the run <b>declares</b>, in
 * declared order, and looks for a group under each of those codes:
 * <ul>
 *   <li>a declared aisle with a group of its code becomes a row;</li>
 *   <li>a declared aisle with no group becomes <b>no row</b>. The detail is unavailable for that
 *       aisle on that tick, which is not the same as an aisle with nothing in it, and a row of
 *       zeros would have said the wrong one;</li>
 *   <li>a group whose code the room does not declare as an aisle is <b>refused</b>. The series
 *       cannot tell whether it is an aisle, a zone or a cluster; calling it an aisle would invent
 *       an association and dropping it in silence would hide one. The refusal names it instead.</li>
 * </ul>
 *
 * <h2>Coverage is a property of the declaration, not of a tick</h2>
 * <p>Whether the declared aisles cover every column, and whether two of them claim the same one,
 * does not change from tick to tick. {@link SiteAisleCoverage} reads that off the declaration once
 * per run, and this projection does not repeat it.
 *
 * @see AisleOperationalRow
 * @see SiteAisleCoverage
 */
final class AisleOperationalProjection {

    private AisleOperationalProjection() {
        throw new AssertionError("AisleOperationalProjection is a stateless projection and is not"
                + " instantiable");
    }

    /**
     * Projects the aisles of one room on one confirmed tick.
     *
     * @param identity the names of the run, which say which aisles the room declares and in which
     *                 order
     * @param roomCode the room the capture belongs to
     * @param step     the capture of a completed tick of that room
     * @return one row per declared aisle the capture published, in declared order, possibly empty
     * @throws IllegalArgumentException if the run does not declare that room, or if the capture
     *                                  publishes a group the room does not declare as an aisle
     */
    static List<AisleOperationalRow> project(SiteSeriesIdentity identity, RoomCode roomCode,
            DatacenterSimulationStepSnapshot step) {
        Objects.requireNonNull(identity, "identity cannot be null");
        Objects.requireNonNull(roomCode, "roomCode cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        List<String> declared = identity.aisleCodes(roomCode);
        Map<String, ServerGroupOperationalSnapshot> groups = step.operationalSnapshot().serverGroups();
        requireNoUndeclaredGroup(roomCode, declared, groups);

        List<AisleOperationalRow> rows = new ArrayList<>(declared.size());
        for (String aisleCode : declared) {
            ServerGroupOperationalSnapshot group = groups.get(aisleCode);
            if (group == null) continue;
            rows.add(new AisleOperationalRow(
                    roomCode,
                    aisleCode,
                    group.installedServerCount(),
                    group.onlineServerCount(),
                    group.averageOnlineTemperatureCelsius(),
                    group.maximumTemperatureCelsius(),
                    group.currentPowerWatts()
            ));
        }
        return List.copyOf(rows);
    }

    private static void requireNoUndeclaredGroup(RoomCode roomCode, List<String> declared,
            Map<String, ServerGroupOperationalSnapshot> groups) {
        Set<String> declaredCodes = Set.copyOf(declared);
        Set<String> undeclared = new LinkedHashSet<>();
        for (String code : groups.keySet()) if (!declaredCodes.contains(code)) undeclared.add(code);
        if (undeclared.isEmpty()) return;
        throw new IllegalArgumentException("room '" + roomCode.value() + "' publishes the server group"
                + (undeclared.size() == 1 ? " " : "s ") + undeclared + ", which it does not declare as"
                + " a hot aisle; the series will not record a group as an aisle on its own authority."
                + " Declared aisles: " + declared);
    }
}

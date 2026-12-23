package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.model.RoomCode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * What the declared hot aisles of a site actually cover, read once off the declaration.
 *
 * <p>Coverage is structural: it depends on which columns each aisle names and which columns the
 * racks use, and neither changes while a run lasts. Reading it per tick would cost something every
 * tick and answer the same thing every time, so it is read once and kept beside the run.
 *
 * <h2>The two routes that resolve an aisle, and where they part</h2>
 * <p>The project resolves aisles twice, by two different rules:
 * <ul>
 *   <li><b>By group.</b> The multi-room route builds one server group per declared aisle holding
 *       every server whose column the aisle names. A column named by two aisles puts its servers in
 *       <b>both</b> groups.</li>
 *   <li><b>By resolver.</b> {@code ConfiguredHotAisleCodeResolver}, which the traditional hot-aisle
 *       history uses, maps each column to <b>one</b> code, keeping the last declaration that names
 *       it, and refuses a column no aisle names.</li>
 * </ul>
 * <p>The two agree exactly while no column is shared, which is the case in every scenario this
 * project ships. {@link #sharedColumns()} is where they would part, and it is reported rather than
 * resolved: deciding which aisle owns a shared column is a modelling decision and not this type's
 * to take.
 *
 * <h2>What it reports and what it does not</h2>
 * <p>It reports facts: the declared aisles, the columns each names, the rack columns no aisle
 * covers, the columns more than one aisle claims, and the columns an aisle names where no rack
 * stands. It invents no association: an uncovered column is left uncovered, and a shared column is
 * left shared.
 */
final class SiteAisleCoverage {

    private final Map<RoomCode, RoomCoverage> roomsByCode;

    private SiteAisleCoverage(Map<RoomCode, RoomCoverage> roomsByCode) {
        this.roomsByCode = roomsByCode;
    }

    /**
     * Reads the coverage of every room of a site.
     *
     * @param site the declaration the run was assembled from
     * @return what its aisles cover, room by room, in declared order
     */
    static SiteAisleCoverage of(DatacenterSiteDefinition site) {
        Objects.requireNonNull(site, "site cannot be null");
        Map<RoomCode, RoomCoverage> rooms = new LinkedHashMap<>();
        for (RoomScopedDatacenterDefinition room : site.rooms())
            rooms.put(room.roomCode(), RoomCoverage.of(room));
        return new SiteAisleCoverage(Collections.unmodifiableMap(rooms));
    }

    /**
     * @return the rooms of the site, in declared order
     */
    List<RoomCode> roomCodes() {
        return List.copyOf(roomsByCode.keySet());
    }

    /**
     * The coverage of one room.
     *
     * @param code the room to read
     * @return its coverage, empty when the site does not declare that room
     */
    Optional<RoomCoverage> findRoom(RoomCode code) {
        Objects.requireNonNull(code, "code cannot be null");
        return Optional.ofNullable(roomsByCode.get(code));
    }

    /**
     * @return whether every room is covered exactly once, with no column left out and none shared
     */
    boolean isClean() {
        return roomsByCode.values().stream().allMatch(RoomCoverage::isClean);
    }

    /**
     * A description of everything that is not clean, for a diagnostic or a report.
     *
     * @return one line per room with something to report, empty when there is nothing
     */
    List<String> describeDiscrepancies() {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<RoomCode, RoomCoverage> entry : roomsByCode.entrySet()) {
            RoomCoverage coverage = entry.getValue();
            if (coverage.isClean()) continue;
            StringBuilder line = new StringBuilder("room '").append(entry.getKey().value())
                    .append("':");
            if (!coverage.uncoveredColumns().isEmpty())
                line.append(" columns no aisle covers ").append(coverage.uncoveredColumns()).append(';');
            if (!coverage.sharedColumns().isEmpty())
                line.append(" columns more than one aisle claims ").append(coverage.sharedColumns())
                        .append(", where the group route and the resolver route disagree;");
            if (!coverage.emptyAisleColumns().isEmpty())
                line.append(" columns an aisle names where no rack stands ")
                        .append(coverage.emptyAisleColumns()).append(';');
            lines.add(line.toString());
        }
        return List.copyOf(lines);
    }

    /**
     * What the aisles of one room cover.
     *
     * @param aisleCodes      the aisles the room declares, in declared order
     * @param columnsByAisle  the columns each of them names, in declared order
     * @param rackColumns     the columns the racks of the room use, sorted
     * @param uncoveredColumns rack columns no aisle names, sorted
     * @param sharedColumns   columns more than one aisle names, sorted
     * @param emptyAisleColumns columns an aisle names where the room has no rack, sorted
     */
    record RoomCoverage(
            List<String> aisleCodes,
            Map<String, List<String>> columnsByAisle,
            List<String> rackColumns,
            List<String> uncoveredColumns,
            List<String> sharedColumns,
            List<String> emptyAisleColumns
    ) {

        RoomCoverage {
            aisleCodes = List.copyOf(aisleCodes);
            Map<String, List<String>> columns = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : columnsByAisle.entrySet())
                columns.put(entry.getKey(), List.copyOf(entry.getValue()));
            columnsByAisle = Collections.unmodifiableMap(columns);
            rackColumns = List.copyOf(rackColumns);
            uncoveredColumns = List.copyOf(uncoveredColumns);
            sharedColumns = List.copyOf(sharedColumns);
            emptyAisleColumns = List.copyOf(emptyAisleColumns);
        }

        private static RoomCoverage of(RoomScopedDatacenterDefinition room) {
            List<HotAisleDefinition> declared = room.definition().layout().hotAisles();
            List<HotAisleDefinition> aisles = declared == null ? List.of() : declared;
            Map<String, List<String>> columnsByAisle = new LinkedHashMap<>();
            Map<String, Integer> claimsByColumn = new LinkedHashMap<>();
            for (HotAisleDefinition aisle : aisles) {
                List<String> columns = aisle.columns() == null ? List.of() : aisle.columns();
                columnsByAisle.put(aisle.code(), columns);
                for (String column : new LinkedHashSet<>(columns))
                    claimsByColumn.merge(column, 1, Integer::sum);
            }
            Set<String> rackColumns = new TreeSet<>();
            List<RackDefinition> racks = room.definition().layout().racks();
            if (racks != null)
                for (RackDefinition rack : racks)
                    if (rack.column() != null) rackColumns.add(rack.column());
            Set<String> uncovered = new TreeSet<>(rackColumns);
            uncovered.removeAll(claimsByColumn.keySet());
            Set<String> shared = new TreeSet<>();
            Set<String> empty = new TreeSet<>();
            for (Map.Entry<String, Integer> entry : claimsByColumn.entrySet()) {
                if (entry.getValue() > 1) shared.add(entry.getKey());
                if (!rackColumns.contains(entry.getKey())) empty.add(entry.getKey());
            }
            return new RoomCoverage(List.copyOf(columnsByAisle.keySet()), columnsByAisle,
                    List.copyOf(rackColumns), List.copyOf(uncovered), List.copyOf(shared),
                    List.copyOf(empty));
        }

        /**
         * @return whether the aisles cover every rack column exactly once and name nothing else
         */
        boolean isClean() {
            return uncoveredColumns.isEmpty() && sharedColumns.isEmpty() && emptyAisleColumns.isEmpty();
        }
    }
}

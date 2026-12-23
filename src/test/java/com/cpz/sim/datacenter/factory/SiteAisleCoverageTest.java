package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.ConfiguredHotAisleCodeResolver;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the declared aisles cover, and where the two ways of resolving one would part.
 *
 * @author CPZ
 */
class SiteAisleCoverageTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    @Test
    void findsTheRealScenarioCoveredExactlyOnce() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);

        SiteAisleCoverage coverage = SiteAisleCoverage.of(site);

        assertTrue(coverage.isClean());
        assertEquals(List.of(), coverage.describeDiscrepancies());
        SiteAisleCoverage.RoomCoverage first =
                coverage.findRoom(new RoomCode("ROOM-01")).orElseThrow();
        assertEquals(List.of("HA01", "HA02", "HA03", "HA04", "HA05"), first.aisleCodes());
        assertEquals(List.of("C01", "C02", "C03", "C04", "C05", "C06", "C07", "C08"),
                first.rackColumns());
        assertEquals(List.of("C02", "C03"), first.columnsByAisle().get("HA02"));
        SiteAisleCoverage.RoomCoverage second =
                coverage.findRoom(new RoomCode("ROOM-02")).orElseThrow();
        assertEquals(List.of("HA01", "HA02", "HA03"), second.aisleCodes());
        assertEquals(List.of("C01", "C02", "C03", "C04"), second.rackColumns());
        assertTrue(coverage.findRoom(new RoomCode("ROOM-GHOST")).isEmpty());
        assertEquals(List.of(new RoomCode("ROOM-01"), new RoomCode("ROOM-02")), coverage.roomCodes());
    }

    @Test
    void agreesWithTheResolverWhereverNoColumnIsShared() {
        DatacenterSiteDefinition site = new JsonDatacenterConfigLoader().loadSite(SCENARIO);
        SiteAisleCoverage coverage = SiteAisleCoverage.of(site);

        for (RoomCode room : coverage.roomCodes()) {
            SiteAisleCoverage.RoomCoverage room0 = coverage.findRoom(room).orElseThrow();
            assertEquals(List.of(), room0.sharedColumns(), room.value());
            // The resolver route, which maps a column to exactly one code, lands on the same aisle
            // the group route would put that column's servers in.
            ConfiguredHotAisleCodeResolver resolver = new ConfiguredHotAisleCodeResolver(
                    site.findRoom(room).orElseThrow().definition().layout().hotAisles());
            for (String column : room0.rackColumns()) {
                String resolved = resolver.apply(new RackLocation(column, "R01"));
                Set<String> byGroup = new LinkedHashSet<>();
                room0.columnsByAisle().forEach((code, columns) -> {
                    if (columns.contains(column)) byGroup.add(code);
                });
                assertEquals(Set.of(resolved), byGroup, room.value() + "/" + column);
            }
        }
    }

    @Test
    void reportsAColumnNoAisleCovers() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                List.of(rack("R01", "C01"), rack("R02", "C02"), rack("R03", "C03")),
                aisle("HA01", "C01"), aisle("HA02", "C02")));

        SiteAisleCoverage.RoomCoverage coverage = SiteAisleCoverage.of(site)
                .findRoom(new RoomCode("ROOM-X")).orElseThrow();

        assertEquals(List.of("C03"), coverage.uncoveredColumns());
        assertEquals(List.of(), coverage.sharedColumns());
        assertFalse(coverage.isClean());
        assertTrue(SiteAisleCoverage.of(site).describeDiscrepancies().get(0).contains("[C03]"));
    }

    @Test
    void reportsAColumnTwoAislesClaimAndSaysWhereTheRoutesPart() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                List.of(rack("R01", "C01"), rack("R02", "C02")),
                aisle("HA01", "C01", "C02"), aisle("HA02", "C02")));

        SiteAisleCoverage coverage = SiteAisleCoverage.of(site);
        SiteAisleCoverage.RoomCoverage room = coverage.findRoom(new RoomCode("ROOM-X")).orElseThrow();

        assertEquals(List.of("C02"), room.sharedColumns());
        assertEquals(List.of(), room.uncoveredColumns());
        assertFalse(coverage.isClean());
        assertTrue(coverage.describeDiscrepancies().get(0).contains("disagree"));
        // The resolver keeps the last declaration that names the column, so it answers HA02 alone,
        // while the group route puts C02's servers in both HA01 and HA02.
        ConfiguredHotAisleCodeResolver resolver = new ConfiguredHotAisleCodeResolver(
                site.rooms().get(0).definition().layout().hotAisles());
        assertEquals("HA02", resolver.apply(new RackLocation("C02", "R02")));
        Set<String> byGroup = new TreeSet<>();
        room.columnsByAisle().forEach((code, columns) -> {
            if (columns.contains("C02")) byGroup.add(code);
        });
        assertEquals(Set.of("HA01", "HA02"), byGroup);
    }

    @Test
    void reportsAnAisleThatNamesAColumnWithNoRack() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                List.of(rack("R01", "C01")),
                aisle("HA01", "C01"), aisle("HA02", "C99")));

        SiteAisleCoverage.RoomCoverage coverage = SiteAisleCoverage.of(site)
                .findRoom(new RoomCode("ROOM-X")).orElseThrow();

        assertEquals(List.of("C99"), coverage.emptyAisleColumns());
        assertEquals(List.of(), coverage.uncoveredColumns());
        assertFalse(coverage.isClean());
    }

    @Test
    void acceptsARoomWithNoAisleAtAllAndSaysSoClearly() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X", List.of(rack("R01", "C01"))));

        SiteAisleCoverage.RoomCoverage coverage = SiteAisleCoverage.of(site)
                .findRoom(new RoomCode("ROOM-X")).orElseThrow();

        assertEquals(List.of(), coverage.aisleCodes());
        // Every column is uncovered, which is what a room with no aisle means, and not an error.
        assertEquals(List.of("C01"), coverage.uncoveredColumns());
        assertFalse(coverage.isClean());
    }

    @Test
    void doesNotFollowWhatItWasBuiltFrom() {
        DatacenterSiteDefinition site = siteOf(room("ROOM-X",
                List.of(rack("R01", "C01")), aisle("HA01", "C01")));
        SiteAisleCoverage.RoomCoverage coverage = SiteAisleCoverage.of(site)
                .findRoom(new RoomCode("ROOM-X")).orElseThrow();

        assertThrows(UnsupportedOperationException.class, () -> coverage.aisleCodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> coverage.rackColumns().clear());
        assertThrows(UnsupportedOperationException.class, () -> coverage.columnsByAisle().clear());
        assertThrows(NullPointerException.class, () -> SiteAisleCoverage.of(null));
    }

    private static HotAisleDefinition aisle(String code, String... columns) {
        return new HotAisleDefinition(code, List.of(columns));
    }

    private static RackDefinition rack(String code, String column) {
        return new RackDefinition(code, column, "A", 2);
    }

    private static DatacenterSiteDefinition siteOf(RoomScopedDatacenterDefinition... rooms) {
        return new DatacenterSiteDefinition("coverage fixture", List.of(rooms));
    }

    private static RoomScopedDatacenterDefinition room(String code, List<RackDefinition> racks,
            HotAisleDefinition... aisles) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code, code), List.of(aisles), racks),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()));
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HotAisleDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.model.RoomCode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names of one run, read once from the declaration.
 *
 * <p>These tests use the real multi-room scenario on purpose: its two rooms reuse the aisle codes
 * {@code HA01} to {@code HA03}, which is exactly the collision the identity exists to resolve.
 *
 * @author CPZ
 */
class SiteSeriesIdentityTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    @Test
    void readsTheRoomsInDeclaredOrder() {
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(scenario(), MINUTE, "run-A");

        assertEquals(List.of(ROOM_01, ROOM_02), identity.roomCodes());
        assertEquals(2, identity.roomCount());
        assertEquals(0, identity.findOrdinal(ROOM_01).orElseThrow());
        assertEquals(1, identity.findOrdinal(ROOM_02).orElseThrow());
        assertEquals("run-A", identity.runId());
        assertEquals(MINUTE, identity.timeStep());
    }

    @Test
    void keepsRepeatedAisleCodesOfDifferentRoomsApart() {
        SiteSeriesIdentity identity = SiteSeriesIdentity.of(scenario(), MINUTE, "run-A");

        List<String> first = identity.aisleCodes(ROOM_01);
        List<String> second = identity.aisleCodes(ROOM_02);

        assertEquals(List.of("HA01", "HA02", "HA03", "HA04", "HA05"), first);
        assertEquals(List.of("HA01", "HA02", "HA03"), second);
        // The codes repeat, so the code alone cannot be a key: only the pair can.
        assertTrue(first.contains("HA01") && second.contains("HA01"));
        assertNotEquals(first, second);
    }

    @Test
    void tellsAnUnknownRoomFromARoomWithoutAisles() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("two shapes",
                List.of(room("ROOM-WITH", List.of(new HotAisleDefinition("HA01", List.of("C01")))),
                        room("ROOM-WITHOUT", List.of())));

        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");

        assertEquals(List.of(), identity.aisleCodes(new RoomCode("ROOM-WITHOUT")));
        assertTrue(identity.findAisleCodes(new RoomCode("ROOM-WITHOUT")).isPresent());
        assertTrue(identity.findAisleCodes(new RoomCode("ROOM-GHOST")).isEmpty());
        assertFalse(identity.declares(new RoomCode("ROOM-GHOST")));
        assertTrue(identity.declares(new RoomCode("ROOM-WITH")));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> identity.aisleCodes(new RoomCode("ROOM-GHOST")));
        assertTrue(refused.getMessage().contains("ROOM-GHOST"));
    }

    @Test
    void acceptsARoomThatDeclaresNoAisleSection() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("no section",
                List.of(room("ROOM-NULL", null)));

        assertEquals(List.of(), SiteSeriesIdentity.of(site, MINUTE, "run-A")
                .aisleCodes(new RoomCode("ROOM-NULL")));
    }

    @Test
    void refusesTwoAislesOfOneRoomUnderOneCode() {
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("colliding",
                List.of(room("ROOM-01", List.of(
                        new HotAisleDefinition("HA01", List.of("C01")),
                        new HotAisleDefinition("HA01", List.of("C02"))))));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SiteSeriesIdentity.of(site, MINUTE, "run-A"));

        assertTrue(refused.getMessage().contains("HA01"));
        assertTrue(refused.getMessage().contains("twice"));
    }

    @Test
    void doesNotFollowTheListItWasBuiltFrom() {
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        rooms.add(room("ROOM-01", List.of(new HotAisleDefinition("HA01", List.of("C01")))));
        DatacenterSiteDefinition site = new DatacenterSiteDefinition("aliased", rooms);

        SiteSeriesIdentity identity = SiteSeriesIdentity.of(site, MINUTE, "run-A");
        rooms.add(room("ROOM-99", List.of()));

        assertEquals(List.of(new RoomCode("ROOM-01")), identity.roomCodes());
        assertEquals(1, identity.roomCount());
        assertThrows(UnsupportedOperationException.class,
                () -> identity.roomCodes().add(new RoomCode("ROOM-99")));
        assertThrows(UnsupportedOperationException.class,
                () -> identity.aisleCodes(ROOM_01).clear());
    }

    @Test
    void mintsADifferentIdForEveryUnnamedRun() {
        DatacenterSiteDefinition site = scenario();

        String first = SiteSeriesIdentity.of(site, MINUTE).runId();
        String second = SiteSeriesIdentity.of(site, MINUTE).runId();

        assertNotEquals(first, second);
        assertTrue(first.startsWith("run-"));
    }

    @Test
    void refusesAnUnusableRunIdOrStep() {
        DatacenterSiteDefinition site = scenario();

        assertThrows(IllegalArgumentException.class, () -> SiteSeriesIdentity.of(site, MINUTE, "  "));
        assertThrows(IllegalArgumentException.class, () -> SiteSeriesIdentity.of(site, MINUTE, "a\nb"));
        assertThrows(IllegalArgumentException.class, () -> SiteSeriesIdentity.of(site, Duration.ZERO, "r"));
        assertThrows(IllegalArgumentException.class,
                () -> SiteSeriesIdentity.of(site, Duration.ofSeconds(-1), "r"));
        assertThrows(NullPointerException.class, () -> SiteSeriesIdentity.of(site, MINUTE, null));
        assertThrows(NullPointerException.class, () -> SiteSeriesIdentity.of(null, MINUTE, "r"));
    }

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    private static RoomScopedDatacenterDefinition room(String code, List<HotAisleDefinition> aisles) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code, code), aisles,
                        base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()));
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The internal plan on its own: the grid, the sources and their agreement with a declaration.
 *
 * <p>Nothing here builds a model, advances an engine, opens a workbook or touches a history: a plan
 * is a value, and checking one must cost nothing but arithmetic and lookups.
 *
 * @author CPZ
 */
class SiteDatasetPlanTest {

    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Duration STEP = Duration.ofSeconds(1);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Path BOOK_01 = Path.of("ROOM-01.xlsx");
    private static final Path BOOK_02 = Path.of("ROOM-02.xlsx");
    private static final RoomDatasetBinding LINK =
            new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1", "P01");

    // Fixtures

    /** A declaration that is well formed as a definition; the plan never builds a model from it. */
    private static DatacenterDefinition room(String code, PowerInputGranularity power,
            TemperatureInputGranularity temperature, DatacenterDataInputMode mode) {
        return new DatacenterDefinition("Room " + code,
                new DatacenterLayoutDefinition(new RoomDefinition(code, "Name " + code),
                        List.of(new RackDefinition("R01", "C01", "R01", List.of("S01")))),
                List.of(new ServerModelDefinition("MODEL", "CPZ", "Model", 100.0f, 300.0f)),
                List.of(new ServerDefinition("C01", "R01", "S01", "MODEL", "OK",
                        ServerRole.GENERAL_PURPOSE, 1.0f)),
                null, null, null, mode, power, temperature, null, null, null);
    }

    private static DatacenterDefinition room(String code) {
        return room(code, PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE,
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
    }

    private static DatacenterSiteDefinition site(DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms)
            scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    private static ReplayRoomSource replay(DatacenterDataInputMode mode, Path workbook) {
        return new ReplayRoomSource(mode, workbook, LINK, Duration.ofSeconds(3));
    }

    private static SiteDatasetPlan.RoomEntry entry(RoomCode room, RoomDatasetSource source) {
        return new SiteDatasetPlan.RoomEntry(room, source);
    }

    private static SiteDatasetPlan twoRoomPlan() {
        return SiteDatasetPlan.of(START, 12, STEP, List.of(
                entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01)),
                entry(ROOM_02, replay(DatacenterDataInputMode.POWER_DRIVEN, BOOK_02))));
    }

    // The grid

    @Test
    void theGridIsTheCommonQueryTimesOfTheRun() {
        SiteDatasetPlan plan = twoRoomPlan();
        assertEquals(START, plan.queryAt(1));
        assertEquals(START.plusSeconds(11), plan.queryAt(12));
        for (int point = 1; point <= plan.points(); point++)
            assertEquals(START.plus(STEP.multipliedBy(point - 1L)), plan.queryAt(point));
        assertThrows(IllegalArgumentException.class, () -> plan.queryAt(0));
        assertThrows(IllegalArgumentException.class, () -> plan.queryAt(13));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 999, SiteDatasetPlan.MAX_POINTS})
    void admittedPointCounts(int points) {
        assertEquals(points, SiteDatasetPlan.of(START, points, STEP,
                List.of(entry(ROOM_01, new SyntheticRoomSource(
                        DatacenterDataInputMode.UTILIZATION_DRIVEN)))).points());
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, SiteDatasetPlan.MAX_POINTS + 1, Integer.MAX_VALUE})
    void refusedPointCounts(int points) {
        assertThrows(IllegalArgumentException.class, () -> SiteDatasetPlan.of(START, points, STEP,
                List.of(entry(ROOM_01, new SyntheticRoomSource(
                        DatacenterDataInputMode.UTILIZATION_DRIVEN)))));
    }

    @Test
    void theStepMustBePositiveAndTheRangeRepresentable() {
        List<SiteDatasetPlan.RoomEntry> rooms = List.of(entry(ROOM_01,
                new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN)));
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1)))
            assertThrows(IllegalArgumentException.class,
                    () -> SiteDatasetPlan.of(START, 2, invalid, rooms));
        // An origin one step before the start, and a last point points-1 steps after it, both have
        // to exist. Neither end is clamped to the representable range.
        assertThrows(IllegalArgumentException.class,
                () -> SiteDatasetPlan.of(Instant.MIN, 1, STEP, rooms));
        assertThrows(IllegalArgumentException.class,
                () -> SiteDatasetPlan.of(Instant.MAX, 2, STEP, rooms));
        assertThrows(IllegalArgumentException.class,
                () -> SiteDatasetPlan.of(START, 1000, Duration.ofSeconds(Long.MAX_VALUE / 2), rooms));
    }

    @Test
    void theGridIsNotAdjustedToAnyNominalCadence() {
        // Two rooms whose workbooks sample every 3 s and every 2 s still share a one-second grid.
        SiteDatasetPlan plan = twoRoomPlan();
        assertEquals(STEP, plan.step());
        assertEquals(12, plan.points());
    }

    // The rooms of a plan

    @Test
    void aRepeatedRoomIsRefusedBeforeTheSourcesBecomeAMap() {
        RoomDatasetSource first = new SyntheticRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN);
        RoomDatasetSource second = replay(DatacenterDataInputMode.POWER_DRIVEN, BOOK_01);
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SiteDatasetPlan.of(START, 1, STEP,
                        List.of(entry(ROOM_01, first), entry(ROOM_02, first), entry(ROOM_01, second))));
        assertTrue(refused.getMessage().contains("rooms[2] repeats room code 'ROOM-01'"),
                refused.getMessage());
        assertTrue(refused.getMessage().contains("rooms[0]"), refused.getMessage());
    }

    @Test
    void roomCodesAreComparedExactlyAsWritten() {
        DatacenterSiteDefinition site = site(room("ROOM-01"));
        // Case and admitted whitespace are part of the code, here as everywhere a RoomCode is used.
        for (String variant : List.of("room-01", "Room-01", " ROOM-01", "ROOM-01 ", "ROOM-01\u00a0")) {
            SiteDatasetPlan plan = SiteDatasetPlan.of(START, 1, STEP, List.of(entry(new RoomCode(variant),
                    replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01))));
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> plan.effectiveSite(site), variant);
            assertTrue(refused.getMessage().contains("no source for: ROOM-01"), refused.getMessage());
            assertTrue(refused.getMessage().contains(variant), refused.getMessage());
        }
        // Two codes that differ only in case are two rooms, not a duplicate.
        assertDoesNotThrow(() -> SiteDatasetPlan.of(START, 1, STEP, List.of(
                entry(new RoomCode("ROOM-01"), replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01)),
                entry(new RoomCode("room-01"), replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_02)))));
    }

    @Test
    void aSingleRoomSiteIsPlannedLikeAnyOther() {
        DatacenterSiteDefinition site = site(room("ROOM-01"));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 3, STEP,
                List.of(entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01))));
        assertDoesNotThrow(() -> plan.effectiveSite(site));
        assertEquals(List.of(ROOM_01), List.copyOf(plan.roomCodes()));
    }

    @Test
    void sourcesMayBeMixedAcrossRooms() {
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 4, STEP, List.of(
                entry(ROOM_01, replay(DatacenterDataInputMode.POWER_DRIVEN, BOOK_01)),
                entry(ROOM_02, new SyntheticRoomSource(
                        DatacenterDataInputMode.TEMPERATURE_DRIVEN))));
        assertTrue(plan.hasReplay());
        assertTrue(plan.sourceOf(ROOM_01).isReplay());
        assertFalse(plan.sourceOf(ROOM_02).isReplay());
        assertFalse(SiteDatasetPlan.of(START, 1, STEP, List.of(entry(ROOM_01,
                new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN))))
                .hasReplay());
        assertThrows(IllegalArgumentException.class, () -> plan.sourceOf(new RoomCode("ROOM-03")));
    }

    @Test
    void laterChangesToTheCallerCollectionsDoNotReachThePlan() {
        List<SiteDatasetPlan.RoomEntry> rooms = new ArrayList<>();
        rooms.add(entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01)));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 2, STEP, rooms);
        rooms.add(entry(ROOM_02, new SyntheticRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN)));
        rooms.clear();
        assertEquals(List.of(ROOM_01), List.copyOf(plan.roomCodes()));

        Map<RoomCode, RoomDatasetSource> live = new LinkedHashMap<>();
        live.put(ROOM_01, new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN));
        SiteDatasetPlan fromMap = new SiteDatasetPlan(START, 2, STEP, live);
        live.put(ROOM_02, new SyntheticRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN));
        assertEquals(List.of(ROOM_01), List.copyOf(fromMap.roomCodes()));
        assertThrows(UnsupportedOperationException.class,
                () -> fromMap.sourcesByRoom().put(ROOM_02, null));
    }

    // Agreement with a declaration

    @Test
    void everyDeclaredRoomNeedsASourceAndNoSourceMayNameAnUnknownRoom() {
        DatacenterSiteDefinition site = site(room("ROOM-01"), room("ROOM-02"));

        SiteDatasetPlan missing = SiteDatasetPlan.of(START, 1, STEP,
                List.of(entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01))));
        IllegalArgumentException absent = assertThrows(IllegalArgumentException.class,
                () -> missing.effectiveSite(site));
        assertTrue(absent.getMessage().contains("no source for: ROOM-02"), absent.getMessage());

        SiteDatasetPlan unknown = SiteDatasetPlan.of(START, 1, STEP, List.of(
                entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01)),
                entry(ROOM_02, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_02)),
                entry(new RoomCode("ROOM-99"), replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_02))));
        IllegalArgumentException foreign = assertThrows(IllegalArgumentException.class,
                () -> unknown.effectiveSite(site));
        assertTrue(foreign.getMessage().contains("the site declares no room: ROOM-99"),
                foreign.getMessage());

        assertDoesNotThrow(() -> twoRoomPlan().effectiveSite(site));
    }

    @Test
    void bothHalvesOfADisagreementAreReportedTogether() {
        DatacenterSiteDefinition site = site(room("ROOM-01"), room("ROOM-02"));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 1, STEP, List.of(
                entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01)),
                entry(new RoomCode("ROOM-99"), replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_02))));
        String message = assertThrows(IllegalArgumentException.class,
                () -> plan.requireRoomsOf(site)).getMessage();
        assertTrue(message.contains("no source for: ROOM-02"), message);
        assertTrue(message.contains("the site declares no room: ROOM-99"), message);
    }

    // The effective definition

    @ParameterizedTest
    @EnumSource(value = DatacenterDataInputMode.class, names = {"UTILIZATION_DRIVEN", "POWER_DRIVEN"})
    void replayAdmitsBothServerModesAndSubstitutesOnlyTheMode(DatacenterDataInputMode mode) {
        DatacenterDefinition declared = room("ROOM-01", PowerInputGranularity.SERVER,
                TemperatureInputGranularity.AISLE, DatacenterDataInputMode.TEMPERATURE_DRIVEN);
        DatacenterSiteDefinition site = site(declared);
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 2, STEP,
                List.of(entry(ROOM_01, replay(mode, BOOK_01))));

        DatacenterDefinition effective = plan.effectiveSite(site).rooms().getFirst().definition();
        assertEquals(mode, effective.dataInputMode());
        assertEquals(PowerInputGranularity.SERVER, effective.powerInputGranularity());
        assertEquals(TemperatureInputGranularity.AISLE, effective.temperatureInputGranularity());
        assertSame(declared.layout(), effective.layout());
        assertSame(declared.servers(), effective.servers());
        assertSame(declared.serverModels(), effective.serverModels());
        assertSame(declared.alertPolicy(), effective.alertPolicy());

        // The declaration is untouched and the copy is a different value.
        assertEquals(DatacenterDataInputMode.TEMPERATURE_DRIVEN, declared.dataInputMode());
        assertEquals(DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                site.rooms().getFirst().definition().dataInputMode());
        assertNotSame(declared, effective);
    }

    @ParameterizedTest
    @EnumSource(DatacenterDataInputMode.class)
    void syntheticAdmitsEveryProductionMode(DatacenterDataInputMode mode) {
        DatacenterSiteDefinition site = site(room("ROOM-01", PowerInputGranularity.RACK,
                TemperatureInputGranularity.RACK, DatacenterDataInputMode.UTILIZATION_DRIVEN));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 2, STEP,
                List.of(entry(ROOM_01, new SyntheticRoomSource(mode))));

        DatacenterDefinition effective = plan.effectiveSite(site).rooms().getFirst().definition();
        assertEquals(mode, effective.dataInputMode());
        // Even for a synthetic room the granularities are the room's own, never the plan's.
        assertEquals(PowerInputGranularity.RACK, effective.powerInputGranularity());
        assertEquals(TemperatureInputGranularity.RACK, effective.temperatureInputGranularity());
    }

    @Test
    void thermalReplayIsRefusedWhenTheSourceIsWritten() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new ReplayRoomSource(DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        BOOK_01, LINK, Duration.ofSeconds(3)));
        assertTrue(refused.getMessage().contains("ServerSamples"), refused.getMessage());
    }

    @Test
    void powerReplayOverRackGranularityIsRefusedAndNeverConverted() {
        DatacenterSiteDefinition site = site(room("ROOM-01", PowerInputGranularity.RACK,
                TemperatureInputGranularity.AISLE, DatacenterDataInputMode.POWER_DRIVEN));
        SiteDatasetPlan plan = SiteDatasetPlan.of(START, 2, STEP,
                List.of(entry(ROOM_01, replay(DatacenterDataInputMode.POWER_DRIVEN, BOOK_01))));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> plan.effectiveSite(site));
        assertTrue(refused.getMessage().contains("RACK power granularity"), refused.getMessage());
        assertTrue(refused.getMessage().contains("not converted"), refused.getMessage());
        assertEquals(PowerInputGranularity.RACK,
                site.rooms().getFirst().definition().powerInputGranularity());

        // The same room is fine for a utilization replay, which reads no power.
        SiteDatasetPlan utilization = SiteDatasetPlan.of(START, 2, STEP,
                List.of(entry(ROOM_01, replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01))));
        assertDoesNotThrow(() -> utilization.effectiveSite(site));
    }

    @Test
    void aMissingWorkbookIsNotASourceOfItsOwn() {
        // The kind is declared, so a path that does not exist stays a replay with a missing file;
        // nothing falls back to the generator, and no source may be built without naming one.
        ReplayRoomSource absent =
                replay(DatacenterDataInputMode.UTILIZATION_DRIVEN, Path.of("does-not-exist.xlsx"));
        assertTrue(absent.isReplay());
        assertThrows(NullPointerException.class, () -> new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, null, LINK, Duration.ofSeconds(3)));
        assertThrows(NullPointerException.class, () -> new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01, null, Duration.ofSeconds(3)));
    }

    @Test
    void theHoldOfAReplayMustBePositive() {
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofNanos(-1)))
            assertThrows(IllegalArgumentException.class,
                    () -> new ReplayRoomSource(DatacenterDataInputMode.UTILIZATION_DRIVEN,
                            BOOK_01, LINK, invalid));
        assertEquals(Duration.ofNanos(1), new ReplayRoomSource(
                DatacenterDataInputMode.UTILIZATION_DRIVEN, BOOK_01, LINK, Duration.ofNanos(1))
                .maximumHold());
    }

    // The declared link

    @Test
    void aLinkIsDeclaredWholeAndItsPartIsOptional() {
        assertEquals("MS08-ROOM-01", LINK.datasetId());
        assertEquals("CPZ-MS08", LINK.configurationId());
        assertEquals("v1", LINK.configurationVersion());
        assertEquals("P01", LINK.partId().orElseThrow());
        assertTrue(new RoomDatasetBinding("d", "c", "v").partId().isEmpty());
        for (String blank : List.of("", " ", "\t")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new RoomDatasetBinding(blank, "c", "v"));
            assertThrows(IllegalArgumentException.class,
                    () -> new RoomDatasetBinding("d", blank, "v"));
            assertThrows(IllegalArgumentException.class,
                    () -> new RoomDatasetBinding("d", "c", blank));
            assertThrows(IllegalArgumentException.class,
                    () -> new RoomDatasetBinding("d", "c", "v", blank));
        }
        assertThrows(NullPointerException.class, () -> new RoomDatasetBinding(null, "c", "v"));
    }
}

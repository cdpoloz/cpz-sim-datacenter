package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a targeted request finds its room, and how it is refused when it has none.
 *
 * <p>Resolution is tested on its own, over the very sessions a site owns, because it is the one step
 * every operation of MS07 starts with and the one that decides which room a change lands in. The
 * questions are always the same: is the code matched <b>exactly</b>, is the session that comes back
 * the one that room really owns, and does a refusal leave everything untouched.
 *
 * @author CPZ
 */
class SiteOperationTargetsTest {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final SiteOperationKind ANY = SiteOperationKind.ROOM_COOLING_ENABLE;

    // Fixtures

    /** A composition-ready room that repeats every local location, told apart only by its code. */
    private static DatacenterDefinition room(String roomCode) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        List<ServerDefinition> servers = new ArrayList<>(base.servers());
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    private static Map<RoomCode, RoomSimulationSession> sessionsOf(DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteSessionFactory()
                .create(new DatacenterSiteDefinition("Site", scoped), STEP, RoomSeedPolicy.of(1234L));
    }

    private static Map<RoomCode, RoomSimulationSession> scenarioSessions() {
        return new DatacenterSiteSessionFactory().create(new JsonDatacenterConfigLoader().loadSite(SCENARIO),
                STEP, RoomSeedPolicy.of(1234L));
    }

    /** Refuses a room-only request, which by construction names no entity. */
    private static SiteOperationRejection rejectionOf(Map<RoomCode, RoomSimulationSession> rooms, RoomCode room) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, room), rooms)).rejection();
    }

    /** Refuses a request that does name an entity, so the entity can be checked in the refusal. */
    private static SiteOperationRejection rejectionOfRequest(Map<RoomCode, RoomSimulationSession> rooms,
            SiteOperationRequest request) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> SiteOperationTargets.room(request, rooms)).rejection();
    }

    // 1. Exact selection

    @Test
    void shouldResolveEachRoomToTheSessionThatRoomOwns() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        RoomSimulationSession first = SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_01), rooms);
        RoomSimulationSession second = SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_02), rooms);

        assertSame(rooms.get(ROOM_01), first, "the live session the site owns, not a copy");
        assertSame(rooms.get(ROOM_02), second);
        assertNotSame(first, second, "two rooms are two sessions");
        assertEquals(ROOM_01, first.roomCode(), "the session agrees with the key it was found under");
        assertEquals(ROOM_02, second.roomCode());
    }

    @Test
    void shouldResolveTheSameSessionHoweverOftenItIsAsked() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        for (int i = 0; i < 5; i++)
            assertSame(rooms.get(ROOM_01), SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_01), rooms), "lookup " + i);
    }

    @Test
    void shouldResolveARoomByAnEqualCodeAndNotOnlyByTheVeryInstance() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        // A fresh record, equal but not identical to the one the site was built from.
        assertSame(rooms.get(ROOM_01), SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, new RoomCode("ROOM-01")), rooms));
    }

    // 2. Two rooms whose local codes repeat

    @Test
    void shouldTellApartTwoRoomsThatRepeatEveryLocalCode() {
        // Same racks, same slots, same servers, same cooling-unit codes: only the room code differs.
        Map<RoomCode, RoomSimulationSession> rooms = sessionsOf(room("ROOM-A"), room("ROOM-B"));
        RoomCode a = new RoomCode("ROOM-A");
        RoomCode b = new RoomCode("ROOM-B");

        RoomSimulationSession first = SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, a), rooms);
        RoomSimulationSession second = SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, b), rooms);

        assertNotSame(first, second, "identical contents are still two rooms");
        assertEquals(a, first.roomCode());
        assertEquals(b, second.roomCode());
        assertNotSame(first.datacenter(), second.datacenter(), "and two models");
    }

    // 3. No implicit selection, not even with a single room

    @Test
    void shouldRefuseACodeASingleRoomSiteDoesNotDeclare() {
        Map<RoomCode, RoomSimulationSession> rooms = sessionsOf(room("ROOM-ONLY"));

        SiteOperationRejection rejection = rejectionOf(rooms, new RoomCode("ROOM-OTHER"));

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, rejection.reason(),
                "one room is not a default room");
        assertEquals(Optional.of(new RoomCode("ROOM-OTHER")), rejection.room());
        assertEquals(1, rooms.size(), "and the only room is still there, untouched");
    }

    @Test
    void shouldStillRequireTheCodeOfTheOnlyRoomOfASingleRoomSite() {
        Map<RoomCode, RoomSimulationSession> rooms = sessionsOf(room("ROOM-ONLY"));

        assertSame(rooms.get(new RoomCode("ROOM-ONLY")),
                SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, new RoomCode("ROOM-ONLY")), rooms));
        assertEquals(SiteOperationReason.MISSING_ARGUMENT, rejectionOf(rooms, (RoomCode) null).reason(),
                "an absent code selects nothing, however few rooms there are");
    }

    // 4. Unknown codes, case and surrounding space

    @Test
    void shouldRefuseACodeThatDiffersOnlyInCase() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        for (String spelling : List.of("room-01", "Room-01", "rOOm-01")) {
            SiteOperationRejection rejection = rejectionOf(rooms, new RoomCode(spelling));
            assertEquals(SiteOperationReason.UNKNOWN_ROOM, rejection.reason(), spelling);
            assertEquals(Optional.of(new RoomCode(spelling)), rejection.room(),
                    "the refusal quotes the code as it was supplied: " + spelling);
        }
    }

    @Test
    void shouldRefuseACodeThatDiffersOnlyInSurroundingSpace() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        for (String spelling : List.of(" ROOM-01", "ROOM-01 ", " ROOM-01 ", "ROOM -01")) {
            SiteOperationRejection rejection = rejectionOf(rooms, new RoomCode(spelling));
            assertEquals(SiteOperationReason.UNKNOWN_ROOM, rejection.reason(),
                    "nothing is trimmed: " + spelling);
            assertEquals(Optional.of(new RoomCode(spelling)), rejection.room(), spelling);
        }
    }

    @Test
    void shouldRefuseACodeNoRoomDeclares() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        SiteOperationRejection rejection = rejectionOf(rooms, new RoomCode("ROOM-99"));

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, rejection.reason());
        assertEquals(ANY, rejection.operation(), "the refused order is named");
        assertTrue(rejection.unitCode().isEmpty(),
                "this request named no entity in the first place, so none is reported");
        assertTrue(rejection.rack().isEmpty());
        assertTrue(rejection.server().isEmpty());
    }

    @Test
    void shouldKeepTheEntityOfARequestThatNamedOneWhenTheRoomIsUnknown() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();
        RoomCode unknown = new RoomCode("ROOM-99");

        SiteOperationRejection unit = rejectionOfRequest(rooms,
                SiteOperationRequest.ofUnit(ANY, unknown, "SUPPLY-C01-C02"));
        SiteOperationRejection server = rejectionOfRequest(rooms, SiteOperationRequest.ofServer(
                SiteOperationKind.SERVER_POWER_OFF, unknown, new ServerLocation("C01", "R01", "S01")));

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, unit.reason());
        assertEquals(Optional.of("SUPPLY-C01-C02"), unit.unitCode(),
                "the room did not resolve, which says nothing about the unit that was named");
        assertEquals(Optional.of(unknown), unit.room());
        assertTrue(unit.server().isEmpty(), "and this order named no server");

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, server.reason());
        assertEquals(Optional.of(new ServerLocation("C01", "R01", "S01")), server.server(),
                "the position is carried whole, column, rack code and slot");
        assertTrue(server.unitCode().isEmpty());
        assertTrue(server.rack().isEmpty(), "and no rack is ever derived for a refusal");
    }

    @Test
    void shouldKeepTheEntityOfARequestThatNamedOneWhenNoRoomWasSupplied() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        SiteOperationRejection rejection = rejectionOfRequest(rooms,
                SiteOperationRequest.ofUnit(ANY, null, "EXHAUST-C01"));

        assertEquals(SiteOperationReason.MISSING_ARGUMENT, rejection.reason());
        assertTrue(rejection.room().isEmpty(), "the absent room is absent");
        assertEquals(Optional.of("EXHAUST-C01"), rejection.unitCode(),
                "and the unit that was supplied is still reported");
    }

    // 5. An absent code

    @Test
    void shouldRefuseAnAbsentRoomCodeAndStillNameTheOperation() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        for (SiteOperationKind kind : SiteOperationKind.values()) {
            SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                    () -> SiteOperationTargets.room(SiteOperationRequest.ofRoom(kind, null), rooms)).rejection();
            assertEquals(SiteOperationReason.MISSING_ARGUMENT, rejection.reason(), kind.name());
            assertEquals(kind, rejection.operation(), "the order survives a missing datum");
            assertTrue(rejection.room().isEmpty(), "and the absent room is absent, not blank");
            assertTrue(rejection.unitCode().isEmpty(), "this request named no entity either");
        }
    }

    // 6. Resolving changes nothing

    @Test
    void shouldNeitherAdvanceNorCaptureWhileResolving() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();
        SimulationTick origin = new SimulationTick(0L, Duration.ZERO, STEP);

        for (int i = 0; i < 3; i++) {
            SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_01), rooms);
            assertThrows(SiteOperationRejectedException.class,
                    () -> SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, new RoomCode("ROOM-99")), rooms));
        }

        for (RoomSimulationSession session : rooms.values()) {
            assertEquals(origin, session.currentTick(), "no room moved");
            assertThrows(IllegalStateException.class, session::captureCurrentStep,
                    "and none has a step to show");
        }
    }

    @Test
    void shouldLeaveTheRoomsResolvableAfterARefusal() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        assertThrows(SiteOperationRejectedException.class,
                () -> SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, new RoomCode("ROOM-99")), rooms));

        assertSame(rooms.get(ROOM_01), SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_01), rooms),
                "a refusal is not a state of the site");
        assertSame(rooms.get(ROOM_02), SiteOperationTargets.room(SiteOperationRequest.ofRoom(ANY, ROOM_02), rooms));
    }

    // 7. The refusal carries values only

    @Test
    void shouldDescribeARefusalWithoutExposingAnythingMutable() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        SiteOperationRejection rejection = rejectionOf(rooms, new RoomCode("ROOM-99"));
        String text = rejection.describe();

        assertTrue(text.contains("ROOM_COOLING_ENABLE"), text);
        assertTrue(text.contains("UNKNOWN_ROOM"), text);
        assertTrue(text.contains("ROOM-99"), text);
        assertEquals(rejection, new SiteOperationRejection(rejection.operation(), rejection.room(),
                rejection.unitCode(), rejection.rack(), rejection.server(), rejection.reason()),
                "every component is a value, so an equal copy is equal");
    }

    @Test
    void shouldQuoteACodeWhoseSpacesWouldOtherwiseBeInvisible() {
        Map<RoomCode, RoomSimulationSession> rooms = scenarioSessions();

        assertTrue(rejectionOf(rooms, new RoomCode("ROOM-01 ")).describe().contains("'ROOM-01 '"),
                "a trailing space must stay visible in the message");
    }
}

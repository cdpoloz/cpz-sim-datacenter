package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.config.validation.DatacenterSiteConfigValidator;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerRole;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author CPZ
 */
class DatacenterSiteCoordinatorTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    // Fixtures

    private static DatacenterSiteDefinition scenario() {
        return new JsonDatacenterConfigLoader().loadSite(SCENARIO);
    }

    /** A composition-ready room that repeats every local location, told apart only by code and factor. */
    private static DatacenterDefinition room(String roomCode, float workloadFactor) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers())
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), server.status(), server.role(), workloadFactor));
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK, base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    private static DatacenterSiteDefinition site(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition definition : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition));
        return new DatacenterSiteDefinition(name, scoped);
    }

    /** The global tick a site stands on after {@code index} confirmed advances of {@link #STEP}. */
    private static SimulationTick tickAt(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** Asserts a site that has confirmed {@code index} advances of {@link #STEP}. */
    private static void assertActiveAt(DatacenterSiteCoordinator coordinator, long index) {
        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, coordinator.state());
        assertEquals(tickAt(index), coordinator.lastCompletedTick());
    }

    /** Asserts the only state a successful construction can reach: ready, at the origin of time. */
    private static void assertReadyAtOrigin(DatacenterSiteCoordinator coordinator, Duration step) {
        assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state());
        SimulationTick tick = coordinator.lastCompletedTick();
        assertEquals(0L, tick.index(), "tick zero is the origin, not a tick that ran");
        assertEquals(Duration.ZERO, tick.elapsedTime());
        assertEquals(step, tick.deltaTime(), "the step is readable from the global tick");
    }

    // 1. The distributed scenario

    @Test
    void shouldStartReadyAtGlobalTickZeroForTheDistributedScenario() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(ROOM_01, ROOM_02), coordinator.roomCodes());
    }

    @Test
    void shouldNotAdvanceAnythingWhenTheQueriesAreRepeated() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        SimulationTick first = coordinator.lastCompletedTick();

        for (int i = 0; i < 5; i++) {
            assertEquals(DatacenterSiteCoordinator.State.READY, coordinator.state(), "query " + i);
            assertEquals(first, coordinator.lastCompletedTick(), "query " + i);
            assertEquals(List.of(ROOM_01, ROOM_02), coordinator.roomCodes(), "query " + i);
        }
        assertReadyAtOrigin(coordinator, STEP);
    }

    // 2. Shape of the site: one room, declared order, repeated local locations

    @Test
    void shouldOwnASiteOfASingleRoomAdaptedFromATraditionalDefinition() {
        DatacenterSiteDefinition single =
                DatacenterSiteDefinition.fromSingleRoom(new JsonDatacenterConfigLoader().load(BASE));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(single, STEP, RoomSeedPolicy.of(1234L));

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(ROOM_01), coordinator.roomCodes());
    }

    @Test
    void shouldKeepDeclarationOrderWhenCodesAreNotAlphabeticalAndLocationsRepeat() {
        // Same racks, same slots, same servers in the three rooms: only the code and the factor differ.
        DatacenterSiteDefinition site = site("Site",
                room("ROOM-Z", 0.25f), room("ROOM-A", 1.0f), room("ROOM-M", 1.5f));
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L));

        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(new RoomCode("ROOM-Z"), new RoomCode("ROOM-A"), new RoomCode("ROOM-M")),
                coordinator.roomCodes(), "the order is the declared one, never alphabetical");
    }

    @Test
    void shouldReturnAnUnmodifiableRoomCodeCollection() {
        DatacenterSiteCoordinator coordinator =
                new DatacenterSiteCoordinator(scenario(), STEP, RoomSeedPolicy.of(1234L));
        List<RoomCode> codes = coordinator.roomCodes();
        RoomCode other = new RoomCode("ROOM-X");

        assertThrows(UnsupportedOperationException.class, () -> codes.add(other));
        assertThrows(UnsupportedOperationException.class, () -> codes.set(0, other));
        assertThrows(UnsupportedOperationException.class, () -> codes.remove(0));
        assertThrows(UnsupportedOperationException.class, codes::clear);
        assertEquals(List.of(ROOM_01, ROOM_02), coordinator.roomCodes(), "the rejected calls changed nothing");
    }

    @Test
    void shouldAcceptAnotherPositiveStepAndValidOverrides() {
        Duration step = Duration.ofMinutes(2);
        RoomCode a = new RoomCode("ROOM-A");
        RoomSeedPolicy policy = RoomSeedPolicy.of(4321L, Map.of(a, 1234L, new RoomCode("ROOM-B"), 0L));
        DatacenterSiteCoordinator coordinator = new DatacenterSiteCoordinator(
                site("S", room("ROOM-A", 1.0f), room("ROOM-B", 1.0f)), step, policy);

        assertReadyAtOrigin(coordinator, step);
        assertEquals(List.of(a, new RoomCode("ROOM-B")), coordinator.roomCodes());
    }

    // 3. Two coordinators built from the same arguments

    @Test
    void shouldGiveEachCoordinatorItsOwnReadySiteFromTheSameArguments() {
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f), room("ROOM-B", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        DatacenterSiteCoordinator first = new DatacenterSiteCoordinator(site, STEP, policy);
        SimulationTick firstTick = first.lastCompletedTick();
        List<RoomCode> firstCodes = first.roomCodes();

        DatacenterSiteCoordinator second = new DatacenterSiteCoordinator(site, STEP, policy);

        assertNotSame(first, second);
        assertReadyAtOrigin(first, STEP);
        assertReadyAtOrigin(second, STEP);
        assertEquals(firstCodes, second.roomCodes(), "both own the same rooms, in the same order");
        // Building the second one left the first exactly where it was.
        assertEquals(DatacenterSiteCoordinator.State.READY, first.state());
        assertEquals(firstTick, first.lastCompletedTick());
        assertEquals(firstCodes, first.roomCodes());
    }

    @Test
    void shouldKeepTwoCoordinatorsIndependentWhenTheyAdvanceAtDifferentRhythms() {
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f), room("ROOM-B", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);
        DatacenterSiteCoordinator fast = new DatacenterSiteCoordinator(site, STEP, policy);
        DatacenterSiteCoordinator slow = new DatacenterSiteCoordinator(site, STEP, policy);

        // The fast one runs three ticks while the slow one stays at the origin.
        for (long expected = 1; expected <= 3; expected++) {
            assertEquals(tickAt(expected), fast.step(), "fast tick " + expected);
            assertActiveAt(fast, expected);
            assertReadyAtOrigin(slow, STEP);
        }

        // The slow one starts: it advances from its own origin, not from where the other one is.
        assertEquals(tickAt(1L), slow.step());
        assertActiveAt(slow, 1L);
        assertActiveAt(fast, 3L);

        // Pause: querying either of them repeatedly moves nothing.
        for (int i = 0; i < 3; i++) {
            assertActiveAt(fast, 3L);
            assertActiveAt(slow, 1L);
        }

        // Resume: only the one that is asked advances.
        assertEquals(tickAt(2L), slow.step());
        assertActiveAt(slow, 2L);
        assertActiveAt(fast, 3L);
        assertEquals(tickAt(4L), fast.step());
        assertActiveAt(fast, 4L);
        assertActiveAt(slow, 2L);
    }

    // 4. Invalid input and failures

    @Test
    void shouldRejectNullArguments() {
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        assertThrows(NullPointerException.class, () -> new DatacenterSiteCoordinator(null, STEP, policy));
        assertThrows(NullPointerException.class, () -> new DatacenterSiteCoordinator(site, null, policy));
        assertThrows(NullPointerException.class, () -> new DatacenterSiteCoordinator(site, STEP, null));
    }

    @Test
    void shouldRejectAZeroOrNegativeStep() {
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L);

        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofMinutes(-10))) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new DatacenterSiteCoordinator(site, invalid, policy));
            assertTrue(failure.getMessage().contains("timeStep"), failure.getMessage());
        }
    }

    @Test
    void shouldRejectAnOverrideOfARoomTheSiteDoesNotDeclare() {
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f));
        RoomSeedPolicy policy = RoomSeedPolicy.of(1234L, Map.of(new RoomCode("ROOM-Z"), 7L));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new DatacenterSiteCoordinator(site, STEP, policy));
        assertTrue(failure.getMessage().contains("ROOM-Z"), failure.getMessage());
    }

    @Test
    void shouldPreserveTheAggregatedSiteValidationDiagnostics() {
        DatacenterDefinition broken = new DatacenterDefinition("Broken",
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-B", "B"), null,
                        List.of(new RackDefinition("R01", "C01", "ROW-01", List.of("S01")))),
                List.of(new ServerModelDefinition("M1", "CPZ", "Demo", 100.0f, 300.0f)),
                List.of(new ServerDefinition("C01", "R01", "S99", "M1", "OK",
                        ServerRole.GENERAL_PURPOSE, 1.0f)));
        DatacenterSiteDefinition site = site("S", room("ROOM-A", 1.0f), broken);

        DatacenterConfigValidationException expected = assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterSiteConfigValidator().validate(site));
        DatacenterConfigValidationException actual = assertThrows(DatacenterConfigValidationException.class,
                () -> new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L)));

        assertEquals(expected.getMessage(), actual.getMessage(), "MS03 diagnostics must reach the caller");
        assertTrue(actual.getMessage().contains("rooms[1] (room code 'ROOM-B')"), actual.getMessage());
    }

    @Test
    void shouldReportAnAssemblyFailureOfALaterRoomAndStillAcceptAValidSiteAfterwards() {
        // MS03b.3 case: a room without cooling builds a model, but the interactive composition rejects it.
        DatacenterDefinition withCooling = room("ROOM-A", 1.0f);
        DatacenterDefinition withoutCooling = new DatacenterDefinition(withCooling.name(),
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-B", "B"),
                        withCooling.layout().hotAisles(), withCooling.layout().racks()),
                withCooling.serverModels(), withCooling.servers(), withCooling.temperature(),
                withCooling.health(), null, withCooling.dataInputMode(), withCooling.powerInputGranularity(),
                withCooling.temperatureInputGranularity(), null, null, withCooling.alertPolicy());
        DatacenterSiteDefinition site = site("S", withCooling, withoutCooling);

        DatacenterBuildException failure = assertThrows(DatacenterBuildException.class,
                () -> new DatacenterSiteCoordinator(site, STEP, RoomSeedPolicy.of(1234L)));
        assertTrue(failure.getMessage().contains("rooms[1]"), failure.getMessage());
        assertTrue(failure.getMessage().contains("ROOM-B"), failure.getMessage());
        assertTrue(failure.getMessage().contains("cooling"), failure.getMessage());
        assertSame(IllegalArgumentException.class, failure.getCause().getClass());
        assertNull(failure.getCause().getCause(), "the cause must not be wrapped twice");

        // The failed attempt left nothing behind: a valid site is still owned normally afterwards.
        DatacenterSiteCoordinator coordinator = assertDoesNotThrow(() ->
                new DatacenterSiteCoordinator(site("S", withCooling), STEP, RoomSeedPolicy.of(1234L)));
        assertReadyAtOrigin(coordinator, STEP);
        assertEquals(List.of(new RoomCode("ROOM-A")), coordinator.roomCodes());
    }
}

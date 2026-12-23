package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Switching one installed server of one room off and on again by operator command.
 *
 * <p>A position is local to its room, and the example site proves it: both of its rooms install a
 * server at {@code C01/R01/S01}, and they are not the same machine — {@code ROOM-01} puts a
 * {@code SRV-DEMO-001} there and {@code ROOM-02} a {@code SRV-AI-001}. Every order therefore names
 * a room, and the tests read both rooms afterwards.
 *
 * <p>Two things are checked that an implementation could easily get wrong: a position that does not
 * exist, an empty slot and an undeclared slot are three different answers; and powering on a server
 * that is already operating must do <b>nothing</b>, so that it cannot erase an alert the health
 * stage raised.
 *
 * @author CPZ
 */
class DatacenterSiteServerAvailabilityTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Installed by both rooms of the example site, with different models. */
    private static final ServerLocation SHARED = new ServerLocation("C01", "R01", "S01");

    // Fixtures

    private static DatacenterSiteCoordinator exampleSite() {
        return new DatacenterSiteCoordinator(new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP,
                RoomSeedPolicy.of(SEED));
    }

    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    private static HardwareStatus status(DatacenterSiteCoordinator site, RoomCode room,
            ServerLocation location) {
        return SiteServerFixtures.health(site, room, location).status();
    }

    private static SiteOperationRejection offRefusal(DatacenterSiteCoordinator site, RoomCode room,
            ServerLocation location) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOffServer(room, location)).rejection();
    }

    private static SiteOperationRejection onRefusal(DatacenterSiteCoordinator site, RoomCode room,
            ServerLocation location) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOnServer(room, location)).rejection();
    }

    // 1. The same position in two rooms is two servers

    @Test
    void shouldInstallTheSharedPositionInBothRoomsWithDifferentModels() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();

        ServerHealthSnapshot first = SiteServerFixtures.health(site, ROOM_01, SHARED);
        ServerHealthSnapshot second = SiteServerFixtures.health(site, ROOM_02, SHARED);

        assertEquals(HardwareStatus.OK, first.status());
        assertEquals(HardwareStatus.OK, second.status());
        assertEquals(first.serverCode(), second.serverCode(), "the rendered code is the same text");
        assertNotEquals(first.temperatureCelsius(), second.temperatureCelsius(),
                "but they are two different machines in two different rooms");
    }

    @Test
    void shouldSwitchOffOnlyTheServerOfTheRoomTheOrderNames() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();

        site.powerOffServer(ROOM_02, SHARED);
        site.step();

        assertEquals(HardwareStatus.OFFLINE, status(site, ROOM_02, SHARED));
        assertEquals(HardwareStatus.OK, status(site, ROOM_01, SHARED),
                "the very same position in the other room is untouched");

        site.powerOnServer(ROOM_02, SHARED);
        site.step();
        assertEquals(HardwareStatus.OK, status(site, ROOM_02, SHARED));
        assertEquals(HardwareStatus.OK, status(site, ROOM_01, SHARED));
    }

    // 2. Three ways not to find a server

    @Test
    void shouldTellApartAnUnknownRackFromAnUndeclaredSlotAndAnEmptySlot() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Empty slots",
                        SiteServerFixtures.asRoom(SiteServerFixtures.base(), "ROOM-E")),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode room = new RoomCode("ROOM-E");

        // C01/R01 declares S01 and S02, and the base installs servers in both. C01/R03 is no rack
        // of this room at all, and S09 is a slot C01/R01 never declared.
        assertEquals(SiteOperationReason.UNKNOWN_SERVER,
                offRefusal(site, room, new ServerLocation("C09", "R01", "S01")).reason());
        assertEquals(SiteOperationReason.UNKNOWN_SERVER,
                offRefusal(site, room, new ServerLocation("C01", "R09", "S01")).reason());
        assertEquals(SiteOperationReason.UNKNOWN_SERVER,
                offRefusal(site, room, new ServerLocation("C01", "R01", "S09")).reason(),
                "a slot the rack never declared names nothing");
    }

    @Test
    void shouldReportAnEmptySlotAsEmptyAndNotAsUnknown() {
        // A room whose rack C01/R01 declares three slots but installs servers in only two of them.
        DatacenterDefinition base = SiteServerFixtures.base();
        List<RackDefinition> racks = base.layout().racks().stream()
                .map(rack -> rack.column().equals("C01") && rack.code().equals("R01")
                        ? new RackDefinition("R01", "C01", "ROW-R01", List.of("S01", "S02", "S03"))
                        : rack)
                .toList();
        DatacenterDefinition room = new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-G", "G"),
                        base.layout().hotAisles(), racks),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Gap", room), STEP, RoomSeedPolicy.of(SEED));

        SiteOperationRejection rejection =
                offRefusal(site, new RoomCode("ROOM-G"), new ServerLocation("C01", "R01", "S03"));

        assertEquals(SiteOperationReason.EMPTY_SLOT, rejection.reason(),
                "the rack declares S03, it simply holds nobody");
        assertEquals(Optional.of(new ServerLocation("C01", "R01", "S03")), rejection.server());
    }

    @Test
    void shouldRefuseAMissingLocationAndAnUnknownRoom() {
        DatacenterSiteCoordinator site = exampleSite();

        SiteOperationRejection missing = offRefusal(site, ROOM_01, null);
        assertEquals(SiteOperationReason.MISSING_ARGUMENT, missing.reason());
        assertEquals(Optional.of(ROOM_01), missing.room(), "the room was supplied and is reported");
        assertTrue(missing.server().isEmpty(), "the position was not, so it is absent");

        SiteOperationRejection unknownRoom = offRefusal(site, new RoomCode("ROOM-99"), SHARED);
        assertEquals(SiteOperationReason.UNKNOWN_ROOM, unknownRoom.reason());
        assertEquals(Optional.of(SHARED), unknownRoom.server(),
                "the position is carried whole, even though the room never resolved");
        assertTrue(unknownRoom.unitCode().isEmpty(), "and this order named no cooling unit");
        assertEquals(1L, site.step().index(), "and the site advances as it would have");
    }

    // 3. Positions are structural, never their rendered text

    @Test
    void shouldNotConfuseTwoPositionsWhoseRenderedCodesAreIdentical() {
        // Two racks: C01 + "R01-S01" and "C01-R01" + "S01". A server in slot S02 of either renders
        // the very same code, "C01-R01-S01-S02", out of two completely different identities.
        DatacenterDefinition base = SiteServerFixtures.base();
        List<RackDefinition> racks = List.of(
                new RackDefinition("R01-S01", "C01", "ROW-A", List.of("S02")),
                new RackDefinition("S01", "C01-R01", "ROW-B", List.of("S02")));
        List<ServerDefinition> servers = List.of(
                new ServerDefinition("C01", "R01-S01", "S02", "SRV-COMPOSITION-001", "OK", null, 1.0f),
                new ServerDefinition("C01-R01", "S01", "S02", "SRV-COMPOSITION-001", "OK", null, 1.0f));
        DatacenterDefinition room = new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition("ROOM-X", "X"), null, racks),
                base.serverModels(), servers, base.temperature(), base.health(),
                ambiguousCooling(base), base.dataInputMode(), base.powerInputGranularity(),
                base.temperatureInputGranularity(), null, null, base.alertPolicy());
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Ambiguous", room), STEP, RoomSeedPolicy.of(SEED));
        RoomCode roomX = new RoomCode("ROOM-X");
        ServerLocation first = new ServerLocation("C01", "R01-S01", "S02");
        ServerLocation second = new ServerLocation("C01-R01", "S01", "S02");
        assertEquals(first.code(), second.code(), "the two render exactly the same text");
        assertNotEquals(first, second, "and are nevertheless two different positions");

        site.powerOffServer(roomX, first);
        site.step();

        assertEquals(HardwareStatus.OFFLINE, status(site, roomX, first));
        assertEquals(HardwareStatus.OK, status(site, roomX, second),
                "the order reached the position it named, not the one that reads the same");
    }

    /** A cooling block for the ambiguous-codes room, whose zones must cover both of its racks. */
    private static com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition ambiguousCooling(
            DatacenterDefinition base) {
        return new com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition(
                List.of(new com.cpz.sim.datacenter.config.definition.CoolingZoneConfigDefinition(
                                "ZONE-A", List.of("C01"), List.of("R01-S01")),
                        new com.cpz.sim.datacenter.config.definition.CoolingZoneConfigDefinition(
                                "ZONE-B", List.of("C01-R01"), List.of("S01"))),
                base.cooling().supplyUnits().stream()
                        .map(unit -> new com.cpz.sim.datacenter.config.definition
                                .SupplyCoolingUnitConfigDefinition(unit.code(),
                                unit.ratedAirflowCubicMetersPerSecond(), unit.ratedElectricalPowerWatts(),
                                unit.ratedCoolingCapacityWatts(), unit.supplyAirTemperatureCelsius(),
                                List.of(new com.cpz.sim.datacenter.config.definition
                                                .CoolingZoneInfluenceConfigDefinition("ZONE-A", 0.5),
                                        new com.cpz.sim.datacenter.config.definition
                                                .CoolingZoneInfluenceConfigDefinition("ZONE-B", 0.5)),
                                unit.initiallyEnabled()))
                        .toList(),
                base.cooling().exhaustUnits().stream()
                        .map(unit -> new com.cpz.sim.datacenter.config.definition
                                .ExhaustCoolingUnitConfigDefinition(unit.code(),
                                unit.ratedAirflowCubicMetersPerSecond(), unit.ratedElectricalPowerWatts(),
                                List.of(new com.cpz.sim.datacenter.config.definition
                                                .CoolingZoneInfluenceConfigDefinition("ZONE-A", 0.5),
                                        new com.cpz.sim.datacenter.config.definition
                                                .CoolingZoneInfluenceConfigDefinition("ZONE-B", 0.5)),
                                unit.initiallyEnabled()))
                        .toList(),
                base.cooling().options());
    }

    // 4. A server declared OFFLINE by the configuration

    @Test
    void shouldSwitchOnAServerThatTheConfigurationDeclaredOffline() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Initial offline",
                        SiteServerFixtures.roomWithInitiallyOffline("ROOM-O", SHARED)),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode room = new RoomCode("ROOM-O");
        site.step();
        ServerHealthSnapshot declared = SiteServerFixtures.health(site, room, SHARED);
        assertEquals(HardwareStatus.OFFLINE, declared.status(), "it starts off, as declared");
        assertEquals(ThermalProtectionState.NORMAL, declared.thermalProtectionState(),
                "and it is off because of the configuration, not because of protection");
        assertEquals(0.0, declared.utilization());

        site.powerOnServer(room, SHARED);
        site.step();

        assertEquals(HardwareStatus.OK, status(site, room, SHARED));
        assertTrue(SiteServerFixtures.health(site, room, SHARED).utilization() > 0.0,
                "and it takes part in the input stage again");
    }

    // 5. Repetition, and an operating server left exactly as it is

    @Test
    void shouldLeaveTheSameStateWhenTheOrderIsRepeated() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();

        for (int i = 0; i < 4; i++) site.powerOffServer(ROOM_01, SHARED);
        site.step();
        assertEquals(HardwareStatus.OFFLINE, status(site, ROOM_01, SHARED));

        for (int i = 0; i < 4; i++) site.powerOnServer(ROOM_01, SHARED);
        site.step();
        assertEquals(HardwareStatus.OK, status(site, ROOM_01, SHARED));
        assertEquals(3L, site.lastCompletedTick().index(), "and exactly three ticks were confirmed");
    }

    @Test
    void shouldNotEraseAnAlertWhenAnOperatingServerIsSwitchedOnAgain() {
        DatacenterSiteCoordinator intervened = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Alerting", SiteServerFixtures.alertingRoom("ROOM-H")),
                STEP, RoomSeedPolicy.of(SEED));
        DatacenterSiteCoordinator control = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Alerting", SiteServerFixtures.alertingRoom("ROOM-H")),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode room = new RoomCode("ROOM-H");
        intervened.step();
        control.step();
        assertEquals(HardwareStatus.ALERT, status(intervened, room, SHARED), "raised on tick 1");

        // From tick 2 the temperature is below the alert threshold and above the clear threshold,
        // so the alert survives only through hysteresis. Clearing it would publish OK.
        for (int tick = 2; tick <= 5; tick++) {
            for (int i = 0; i < 3; i++) intervened.powerOnServer(room, SHARED);
            intervened.step();
            control.step();
            ServerHealthSnapshot held = SiteServerFixtures.health(intervened, room, SHARED);
            assertEquals(HardwareStatus.ALERT, held.status(), "tick " + tick);
            assertTrue(held.temperatureCelsius() < 33.0,
                    "tick " + tick + ": held by hysteresis, not by the current temperature");
            SingleRoomEquivalence.assertSameStep(capture(control, room), capture(intervened, room),
                    "powering on an operating server changes nothing, tick " + tick);
        }
    }

    // 6. Taking part in the input stage, per mode

    @Test
    void shouldStopTakingPartInTheUtilizationInputWhenSwitchedOff() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();
        assertTrue(SiteServerFixtures.health(site, ROOM_01, SHARED).utilization() > 0.0);

        site.powerOffServer(ROOM_01, SHARED);
        site.step();

        ServerHealthSnapshot off = SiteServerFixtures.health(site, ROOM_01, SHARED);
        assertEquals(0.0, off.utilization(), "an offline server carries no load");
        assertEquals(HardwareStatus.OFFLINE, off.status());
    }

    @Test
    void shouldGiveTheWholeRackDemandToTheServersLeftOnline() {
        DatacenterSiteCoordinator intervened = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Rack power",
                        SiteServerFixtures.rackPowerDrivenRoom("ROOM-P")), STEP, RoomSeedPolicy.of(SEED));
        DatacenterSiteCoordinator control = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Rack power",
                        SiteServerFixtures.rackPowerDrivenRoom("ROOM-P")), STEP, RoomSeedPolicy.of(SEED));
        RoomCode room = new RoomCode("ROOM-P");
        ServerLocation neighbour = new ServerLocation("C01", "R01", "S02");
        intervened.step();
        control.step();
        assertEquals(power(control, room, neighbour), power(intervened, room, neighbour), 0.0,
                "same seed, same rack power");
        assertEquals(rackPower(control, room, "R01") / 2.0, power(control, room, neighbour), 1e-9,
                "two identical online servers split the rack demand evenly");

        intervened.powerOffServer(room, SHARED);
        intervened.step();
        control.step();

        assertEquals(0.0, power(intervened, room, SHARED), "the server switched off draws nothing");
        assertEquals(rackPower(intervened, room, "R01"), power(intervened, room, neighbour), 1e-9,
                "and the whole of what the rack now draws goes to the one server left online");
        assertTrue(rackPower(intervened, room, "R01") < rackPower(control, room, "R01"),
                "the rack itself draws less, because its demand is aggregated over online servers"
                        + " alone and one of the two is gone");
        assertEquals(power(control, room, new ServerLocation("C01", "R02", "S01")),
                power(intervened, room, new ServerLocation("C01", "R02", "S01")), 0.0,
                "while another rack of the same room is untouched");
    }

    /** What every server installed in one rack of a room drew at the last confirmed tick. */
    private static double rackPower(DatacenterSiteCoordinator site, RoomCode room, String rackCode) {
        return capture(site, room).energySnapshot().servers().stream()
                .filter(server -> server.serverCode().startsWith("C01-" + rackCode + "-"))
                .mapToDouble(com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot::currentPowerWatts)
                .sum();
    }

    private static double power(DatacenterSiteCoordinator site, RoomCode room, ServerLocation location) {
        return capture(site, room).energySnapshot().servers().stream()
                .filter(server -> server.serverCode().equals(location.code()))
                .mapToDouble(com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot::currentPowerWatts)
                .findFirst().orElseThrow();
    }

    // 7. Publication and restart

    @Test
    void shouldShowTheEffectOnlyInTheNextConfirmedTick() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

        site.powerOffServer(ROOM_01, SHARED);

        assertSame(published, site.lastSnapshot().orElseThrow());
        assertEquals(HardwareStatus.OK, status(site, ROOM_01, SHARED), "tick 1 still describes tick 1");
        site.step();
        assertEquals(HardwareStatus.OFFLINE, status(site, ROOM_01, SHARED));
    }

    @Test
    void shouldDiscardTheAvailabilityInterventionOnARestart() {
        DatacenterSiteCoordinator site = exampleSite();
        site.powerOffServer(ROOM_01, SHARED);
        site.step();
        assertEquals(HardwareStatus.OFFLINE, status(site, ROOM_01, SHARED));

        site.restart();
        site.step();

        assertEquals(HardwareStatus.OK, status(site, ROOM_01, SHARED), "the declared status is back");
        assertEquals(1L, site.lastCompletedTick().index());
    }

    @Test
    void shouldLeaveTheOtherRoomIdenticalToAControlRun() {
        DatacenterSiteCoordinator intervened = exampleSite();
        DatacenterSiteCoordinator control = exampleSite();
        intervened.step();
        control.step();

        intervened.powerOffServer(ROOM_01, SHARED);
        for (int tick = 2; tick <= 4; tick++) {
            intervened.step();
            control.step();
            SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                    "the untouched room, tick " + tick);
        }
        assertEquals(HardwareStatus.OFFLINE, status(intervened, ROOM_01, SHARED));
    }
}

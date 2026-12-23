package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Putting one dedicated rack cooling unit of one room into and out of service.
 *
 * <p>Two things make this family different from room cooling, and both are pinned down here. It is
 * <b>optional</b>: a room may declare none, and every room on the conventional thermal route has
 * none, which is a different answer from an unknown code. And its units are tied to a <b>rack</b>,
 * identified by column and rack code together — the dedicated fixture below declares {@code R01} in
 * two different columns on purpose, so a resolution that looked only at the rack code would address
 * the wrong equipment.
 *
 * <p>The example site does not repeat its dedicated codes between rooms, so a minimal fixture that
 * does is used for the cases where that matters,
 * {@code src/test/resources/datacenter/rack-cooling-repeated-codes.json}.
 *
 * @author CPZ
 */
class DatacenterSiteRackCoolingTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Path REPEATED =
            Path.of("src/test/resources/datacenter/rack-cooling-repeated-codes.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode ALPHA = new RoomCode("ROOM-ALPHA");
    private static final RoomCode BETA = new RoomCode("ROOM-BETA");

    /** Declared by ROOM-01 of the example site only. */
    private static final String ROOM_01_UNIT = "RACK-COOLING-C01-R01";
    /** Declared by ROOM-02 of the example site only. */
    private static final String ROOM_02_UNIT = "RACK-COOLING-C02-R05";
    /** Declared by both rooms of the repeated-codes fixture, on C01/R01. */
    private static final String SHARED_ALPHA = "RACK-COOLING-ALPHA";
    /** Declared by both rooms of the repeated-codes fixture, on C02/R01. */
    private static final String SHARED_BETA = "RACK-COOLING-BETA";

    // Fixtures

    private static DatacenterSiteCoordinator exampleSite() {
        return new DatacenterSiteCoordinator(new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP,
                RoomSeedPolicy.of(SEED));
    }

    /** One body, two rooms: the dedicated unit codes are therefore identical in both. */
    private static DatacenterSiteDefinition repeatedCodesSite() {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(REPEATED);
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (RoomCode code : List.of(ALPHA, BETA))
            rooms.add(new RoomScopedDatacenterDefinition(withRoom(base, code.value())));
        return new DatacenterSiteDefinition("MS07c repeated dedicated codes", rooms);
    }

    private static DatacenterDefinition withRoom(DatacenterDefinition base, String roomCode) {
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy());
    }

    private static DatacenterSiteCoordinator repeatedCodes() {
        return new DatacenterSiteCoordinator(repeatedCodesSite(), STEP, RoomSeedPolicy.of(SEED));
    }

    /** Two rooms with no dedicated cooling and no coupled room-air model at all. */
    private static DatacenterSiteCoordinator withoutDedicatedCooling() {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(BASE);
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>();
        for (String code : List.of("ROOM-A", "ROOM-B"))
            rooms.add(new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                    new DatacenterLayoutDefinition(new RoomDefinition(code, "Room " + code),
                            base.layout().hotAisles(), base.layout().racks()),
                    base.serverModels(), base.servers(), base.temperature(), base.health(),
                    base.cooling(), DatacenterDataInputMode.UTILIZATION_DRIVEN,
                    PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK,
                    null, null, base.alertPolicy())));
        return new DatacenterSiteCoordinator(new DatacenterSiteDefinition("Bare", rooms), STEP,
                RoomSeedPolicy.of(SEED));
    }

    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    private static RackCoolingUnitThermalSnapshot unit(DatacenterSiteCoordinator site, RoomCode room,
            String code) {
        return capture(site, room).rackCoolingSnapshot().orElseThrow().findUnit(code)
                .orElseThrow(() -> new AssertionError(
                        "room " + room.value() + " published no dedicated unit " + code));
    }

    private static boolean enabled(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return unit(site, room, code).equipment().enabled();
    }

    private static SiteOperationRejection refusalOf(DatacenterSiteCoordinator site, RoomCode room,
            String code, boolean enable) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.setRackCoolingUnitEnabled(room, code, enable)).rejection();
    }

    // 1. The thermal model consumes the very controller an order reaches

    @Test
    void shouldFeedTheThermalModelFromTheStateAnOrderWrites() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();
        RackCoolingUnitThermalSnapshot before = unit(site, ROOM_01, ROOM_01_UNIT);
        assertTrue(before.equipment().enabled(), "the example site starts it in service");
        assertTrue(before.equipment().currentElectricalPowerWatts() > 0.0);

        site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.step();

        RackCoolingUnitThermalSnapshot after = unit(site, ROOM_01, ROOM_01_UNIT);
        assertFalse(after.equipment().enabled());
        assertEquals(0.0, after.equipment().currentElectricalPowerWatts(),
                "a unit out of service draws nothing, and the model read that from the order");
        assertEquals(0.0, after.equipment().currentAirflowCubicMetersPerSecond());
        assertEquals(0.0, after.actualCoolingPowerWatts(), "and removes no heat");
        assertEquals(0.0, after.electricalEnergyJoules(), "and contributes no electrical energy");
    }

    @Test
    void shouldTellElectricalPowerApartFromRefrigerationCapacity() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();

        RackCoolingUnitThermalSnapshot on = unit(site, ROOM_01, ROOM_01_UNIT);

        assertEquals(CoolingUnitType.RACK, on.equipment().type());
        assertEquals(1000.0, on.equipment().ratedElectricalPowerWatts(), "what it consumes");
        assertEquals(1000.0, on.equipment().currentElectricalPowerWatts());
        assertEquals(4000.0, on.equipment().currentCoolingPowerWatts(),
                "what it is nominally able to remove, which is not what it consumes");
        assertNotEquals(on.equipment().currentElectricalPowerWatts(),
                on.equipment().currentCoolingPowerWatts());
        assertTrue(on.actualCoolingPowerWatts() <= on.equipment().currentCoolingPowerWatts(),
                "and the heat actually removed never exceeds the nominal capacity");
    }

    @Test
    void shouldCountTheDedicatedElectricalConsumptionExactlyOnce() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();
        double withAllUnits = capture(site, ROOM_01).facilityEnergySnapshot().orElseThrow()
                .rackCoolingPowerWatts();
        double declared = capture(site, ROOM_01).rackCoolingSnapshot().orElseThrow().units().stream()
                .mapToDouble(unit -> unit.equipment().currentElectricalPowerWatts()).sum();
        assertEquals(declared, withAllUnits, 1e-9, "the facility total is the sum of the units, once");

        site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.step();

        double afterwards = capture(site, ROOM_01).facilityEnergySnapshot().orElseThrow()
                .rackCoolingPowerWatts();
        assertEquals(withAllUnits - 1000.0, afterwards, 1e-9,
                "taking one 1000 W unit out of service removes exactly 1000 W, not twice that");
    }

    // 2. Column and rack code together

    @Test
    void shouldTellApartTwoRacksThatShareARackCodeInDifferentColumns() {
        DatacenterSiteCoordinator site = repeatedCodes();
        site.step();
        assertEquals(new RackLocation("C01", "R01"), unit(site, ALPHA, SHARED_ALPHA).rackLocation());
        assertEquals(new RackLocation("C02", "R01"), unit(site, ALPHA, SHARED_BETA).rackLocation());

        site.setRackCoolingUnitEnabled(ALPHA, SHARED_ALPHA, false);
        site.step();

        assertFalse(enabled(site, ALPHA, SHARED_ALPHA), "C01/R01 went out of service");
        assertTrue(enabled(site, ALPHA, SHARED_BETA),
                "and C02/R01, which shares the rack code R01, did not");
    }

    @Test
    void shouldReportTheCompleteRackLocationOfTheAddressedUnit() {
        DatacenterSiteCoordinator site = repeatedCodes();

        // A rack that has no dedicated unit is reachable by no code at all.
        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ALPHA, "RACK-COOLING-C01-R02", false).reason());

        site.setRackCoolingUnitEnabled(ALPHA, SHARED_BETA, false);
        site.step();
        assertEquals(new RackLocation("C02", "R01"), unit(site, ALPHA, SHARED_BETA).rackLocation());
        assertFalse(enabled(site, ALPHA, SHARED_BETA));
    }

    // 3. Dedicated codes repeated between rooms

    @Test
    void shouldAddressTheRightRoomWhenBothRoomsDeclareTheSameDedicatedCodes() {
        DatacenterSiteCoordinator site = repeatedCodes();
        site.step();
        assertTrue(enabled(site, ALPHA, SHARED_ALPHA));
        assertTrue(enabled(site, BETA, SHARED_ALPHA), "the very same code in the other room");

        site.setRackCoolingUnitEnabled(BETA, SHARED_ALPHA, false);
        site.step();

        assertFalse(enabled(site, BETA, SHARED_ALPHA), "the room the order named");
        assertTrue(enabled(site, ALPHA, SHARED_ALPHA), "and not the one it did not");
    }

    @Test
    void shouldRefuseADedicatedCodeOfAnotherRoomOfTheExampleSite() {
        DatacenterSiteCoordinator site = exampleSite();

        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ROOM_01, ROOM_02_UNIT, false).reason());
        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ROOM_02, ROOM_01_UNIT, false).reason());

        // And each one is accepted by the room that does declare it.
        site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.setRackCoolingUnitEnabled(ROOM_02, ROOM_02_UNIT, false);
        site.step();
        assertFalse(enabled(site, ROOM_01, ROOM_01_UNIT));
        assertFalse(enabled(site, ROOM_02, ROOM_02_UNIT));
    }

    // 4. Installations with and without dedicated cooling

    @Test
    void shouldRefuseAnOrderInARoomThatDeclaresNoDedicatedCooling() {
        DatacenterSiteCoordinator site = withoutDedicatedCooling();

        SiteOperationRejection rejection = refusalOf(site, new RoomCode("ROOM-A"), ROOM_01_UNIT, false);

        assertEquals(SiteOperationReason.NO_RACK_COOLING, rejection.reason(),
                "no equipment at all is not the same as an unknown code");
        assertEquals(Optional.of(ROOM_01_UNIT), rejection.unitCode());
        assertTrue(rejection.rack().isEmpty(), "nothing resolved, so no rack is named");
    }

    @Test
    void shouldStillAdvanceARoomThatHasNoDedicatedCooling() {
        DatacenterSiteCoordinator site = withoutDedicatedCooling();

        refusalOf(site, new RoomCode("ROOM-A"), "ANYTHING", true);

        assertEquals(1L, site.step().index(), "a refusal does not stop the site");
        assertTrue(capture(site, new RoomCode("ROOM-A")).rackCoolingSnapshot().isEmpty(),
                "and the room goes on publishing no dedicated capture");
    }

    // 5. The two families stay apart

    @Test
    void shouldRefuseARoomUnitCodeGivenToTheDedicatedFamily() {
        DatacenterSiteCoordinator site = exampleSite();

        SiteOperationRejection rejection = refusalOf(site, ROOM_01, "SUPPLY-C01-C02", true);

        assertEquals(SiteOperationReason.WRONG_UNIT_FAMILY, rejection.reason());
        assertEquals(SiteOperationKind.RACK_COOLING_ENABLE, rejection.operation());
    }

    @Test
    void shouldRefuseADedicatedCodeGivenToTheRoomFamily() {
        DatacenterSiteCoordinator site = exampleSite();

        SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, true)).rejection();

        assertEquals(SiteOperationReason.WRONG_UNIT_FAMILY, rejection.reason(),
                "the schema forbids one code in both families, so this is never ambiguous");
        assertEquals(SiteOperationKind.ROOM_COOLING_ENABLE, rejection.operation());
    }

    // 6. Repetition and refusals

    @Test
    void shouldLeaveTheSameStateWhenTheOrderIsRepeated() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();

        for (int i = 0; i < 4; i++) site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.step();
        assertFalse(enabled(site, ROOM_01, ROOM_01_UNIT));

        for (int i = 0; i < 4; i++) site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.step();
        assertFalse(enabled(site, ROOM_01, ROOM_01_UNIT), "repeating changes nothing");
        assertEquals(3L, site.lastCompletedTick().index());
    }

    @Test
    void shouldRefuseAMissingCodeAndAnUnknownRoom() {
        DatacenterSiteCoordinator site = exampleSite();

        assertEquals(SiteOperationReason.MISSING_ARGUMENT, refusalOf(site, ROOM_01, null, true).reason());
        assertEquals(SiteOperationReason.UNKNOWN_ROOM,
                refusalOf(site, new RoomCode("ROOM-99"), ROOM_01_UNIT, true).reason());
        assertEquals(DatacenterSiteCoordinator.State.READY, site.state());
        assertEquals(1L, site.step().index(), "and the site advances as it would have");
    }

    // 7. Only the equipment addressed changes, and only inside its room

    @Test
    void shouldLeaveTheOtherRoomIdenticalToAControlRun() {
        DatacenterSiteCoordinator intervened = exampleSite();
        DatacenterSiteCoordinator control = exampleSite();
        intervened.step();
        control.step();

        intervened.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        for (int tick = 2; tick <= 4; tick++) {
            intervened.step();
            control.step();
            SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                    "the untouched room, tick " + tick);
        }

        assertFalse(enabled(intervened, ROOM_01, ROOM_01_UNIT));
        assertTrue(enabled(control, ROOM_01, ROOM_01_UNIT));
    }

    @Test
    void shouldLeaveTheOtherDedicatedUnitsOfTheSameRoomUntouched() {
        DatacenterSiteCoordinator intervened = exampleSite();
        DatacenterSiteCoordinator control = exampleSite();
        intervened.step();
        control.step();

        intervened.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        intervened.step();
        control.step();

        for (RackCoolingUnitThermalSnapshot other
                : capture(control, ROOM_01).rackCoolingSnapshot().orElseThrow().units()) {
            String code = other.equipment().unitCode();
            if (code.equals(ROOM_01_UNIT)) continue;
            assertEquals(other.equipment().enabled(), enabled(intervened, ROOM_01, code),
                    "unit " + code + " was not addressed and kept its state");
        }
        assertFalse(enabled(intervened, ROOM_01, ROOM_01_UNIT));
    }

    @Test
    void shouldKeepTheLegitimatePhysicalEffectsInsideTheRoomThatOwnsThem() {
        DatacenterSiteCoordinator intervened = exampleSite();
        DatacenterSiteCoordinator control = exampleSite();
        intervened.step();
        control.step();

        intervened.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        for (int tick = 2; tick <= 5; tick++) {
            intervened.step();
            control.step();
        }

        // Inside ROOM-01 the rack that lost its cooling runs warmer, which is the legitimate effect.
        assertTrue(unit(intervened, ROOM_01, ROOM_01_UNIT).airTemperatureCelsius()
                        > unit(control, ROOM_01, ROOM_01_UNIT).airTemperatureCelsius(),
                "a rack whose dedicated unit is out of service heats up");
        // And it stays inside ROOM-01.
        SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                "ROOM-02 after five ticks");
    }

    // 8. Publication and restart

    @Test
    void shouldShowTheEffectOnlyInTheNextConfirmedTick() {
        DatacenterSiteCoordinator site = exampleSite();
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();

        site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);

        assertSame(published, site.lastSnapshot().orElseThrow());
        assertTrue(enabled(site, ROOM_01, ROOM_01_UNIT), "tick 1 still describes tick 1");
        site.step();
        assertFalse(enabled(site, ROOM_01, ROOM_01_UNIT), "tick 2 is where it shows");
    }

    @Test
    void shouldDiscardTheDedicatedInterventionOnARestart() {
        DatacenterSiteCoordinator site = exampleSite();
        site.setRackCoolingUnitEnabled(ROOM_01, ROOM_01_UNIT, false);
        site.step();
        assertFalse(enabled(site, ROOM_01, ROOM_01_UNIT));

        site.restart();
        site.step();

        assertTrue(enabled(site, ROOM_01, ROOM_01_UNIT), "the declared initial state is back");
        assertEquals(1L, site.lastCompletedTick().index());
    }
}

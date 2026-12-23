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
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Putting one SUPPLY or EXHAUST unit of one room into and out of service.
 *
 * <p>The example site is what makes these tests worth writing: both of its rooms declare a unit
 * called {@code SUPPLY-C01-C02}, and the two start in <b>opposite</b> states — out of service in
 * {@code ROOM-01}, in service in {@code ROOM-02}. An order that resolved by code alone, or that
 * fell back to some default room, would be invisible in one room and wrong in the other, so every
 * test below reads <b>both</b> rooms after every step.
 *
 * <p>Effects are read where a consumer would read them: in the publication of the next confirmed
 * tick. Nothing here reaches a cooling system, and nothing is asserted from a live object.
 *
 * @author CPZ
 */
class DatacenterSiteRoomCoolingTest {

    private static final Path SCENARIO = Path.of("data", "config", "datacenter-multiroom.json");
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");

    /** Declared by both rooms of the example site, and initially in opposite states. */
    private static final String SHARED_SUPPLY = "SUPPLY-C01-C02";
    /** Declared by ROOM-01 only. */
    private static final String ROOM_01_ONLY_SUPPLY = "SUPPLY-C05-C06";
    /** Declared by ROOM-01 only. */
    private static final String ROOM_01_ONLY_EXHAUST = "EXHAUST-C04-C05";
    /** Declared by ROOM-02 only. */
    private static final String ROOM_02_ONLY_EXHAUST = "EXHAUST-C04";
    /** Declared by both rooms. */
    private static final String SHARED_EXHAUST = "EXHAUST-C01";

    // Fixtures

    private static DatacenterSiteCoordinator site() {
        return new DatacenterSiteCoordinator(new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP,
                RoomSeedPolicy.of(SEED));
    }

    /** The same room twice, on the conventional thermal route: no coupled room-air block. */
    private static DatacenterSiteCoordinator conventionalSite() {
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
        return new DatacenterSiteCoordinator(new DatacenterSiteDefinition("Conventional", rooms), STEP,
                RoomSeedPolicy.of(SEED));
    }

    /** The published capture of one room of the last confirmed tick. */
    private static DatacenterSimulationStepSnapshot capture(DatacenterSiteCoordinator site, RoomCode room) {
        return site.lastSnapshot().orElseThrow().rooms().get(room);
    }

    /** The published state of one cooling unit of one room, at the last confirmed tick. */
    private static CoolingUnitSnapshot unit(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return capture(site, room).coolingSnapshot().orElseThrow().units().stream()
                .filter(snapshot -> snapshot.unitCode().equals(code))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "room " + room.value() + " published no unit " + code));
    }

    private static boolean enabled(DatacenterSiteCoordinator site, RoomCode room, String code) {
        return unit(site, room, code).enabled();
    }

    private static SiteOperationRejection refusalOf(DatacenterSiteCoordinator site, RoomCode room,
            String code, boolean enable) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.setRoomCoolingUnitEnabled(room, code, enable)).rejection();
    }

    // 1. What the example site really declares

    @Test
    void shouldStartWithTheSharedCodeInOppositeStatesInTheTwoRooms() {
        DatacenterSiteCoordinator site = site();

        site.step();

        assertFalse(enabled(site, ROOM_01, SHARED_SUPPLY), "ROOM-01 declares it initially disabled");
        assertTrue(enabled(site, ROOM_02, SHARED_SUPPLY), "ROOM-02 declares the same code enabled");
        assertEquals(CoolingUnitType.SUPPLY, unit(site, ROOM_01, SHARED_SUPPLY).type());
    }

    @Test
    void shouldReportNoActivityForADisabledUnitAndRatedPowerForAnEnabledOne() {
        DatacenterSiteCoordinator site = site();

        site.step();

        CoolingUnitSnapshot off = unit(site, ROOM_01, SHARED_SUPPLY);
        assertEquals(0.0, off.currentAirflowCubicMetersPerSecond(), "a unit out of service moves no air");
        assertEquals(0.0, off.currentElectricalPowerWatts(), "and draws no power");
        CoolingUnitSnapshot on = unit(site, ROOM_02, SHARED_SUPPLY);
        assertTrue(on.currentAirflowCubicMetersPerSecond() > 0.0);
        assertEquals(on.ratedElectricalPowerWatts(), on.currentElectricalPowerWatts(),
                "a unit in service draws its rated power");
    }

    // 2. The script of the encargo: disable only in ROOM-02, then enable only in ROOM-01

    @Test
    void shouldDisableOnlyInTheRoomTheOrderNamesAndThenEnableOnlyInTheOther() {
        DatacenterSiteCoordinator site = site();
        site.step();
        assertFalse(enabled(site, ROOM_01, SHARED_SUPPLY));
        assertTrue(enabled(site, ROOM_02, SHARED_SUPPLY));

        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, false);
        site.step();

        assertFalse(enabled(site, ROOM_02, SHARED_SUPPLY), "the room the order named changed");
        assertFalse(enabled(site, ROOM_01, SHARED_SUPPLY), "and the other room did not");

        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.step();

        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY), "the second order reached ROOM-01 only");
        assertFalse(enabled(site, ROOM_02, SHARED_SUPPLY), "ROOM-02 kept what the first order left");
    }

    // 3. Repetition and opposite orders before the same tick

    @Test
    void shouldLeaveTheSameStateWhenAnOrderIsRepeated() {
        DatacenterSiteCoordinator site = site();
        site.step();

        for (int i = 0; i < 4; i++) site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.step();
        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY), "four identical orders are one state");

        for (int i = 0; i < 4; i++) site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.step();
        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY), "and repeating them again changes nothing");
        assertEquals(3L, site.lastCompletedTick().index());
    }

    @Test
    void shouldKeepOnlyTheLastOfSeveralOppositeOrdersBeforeTheSameTick() {
        DatacenterSiteCoordinator site = site();
        site.step();

        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, false);
        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.step();

        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY), "the state the last order asked for");
        assertEquals(2L, site.lastCompletedTick().index(), "and exactly one tick was confirmed");
    }

    @Test
    void shouldSeeTheEffectiveStateFromTheNextOrderWithoutAdvancing() {
        DatacenterSiteCoordinator site = site();

        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, false);
        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, true);
        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, false);
        site.step();

        assertFalse(enabled(site, ROOM_02, SHARED_SUPPLY),
                "orders apply synchronously, so the last one is the one that stands");
    }

    // 4. The exhaust family

    @Test
    void shouldControlAnExhaustUnitTheSameWay() {
        DatacenterSiteCoordinator site = site();
        site.step();
        assertFalse(enabled(site, ROOM_01, SHARED_EXHAUST), "ROOM-01 starts it disabled");
        assertTrue(enabled(site, ROOM_02, SHARED_EXHAUST), "ROOM-02 starts it enabled");

        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_EXHAUST, true);
        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_EXHAUST, false);
        site.step();

        assertTrue(enabled(site, ROOM_01, SHARED_EXHAUST));
        assertFalse(enabled(site, ROOM_02, SHARED_EXHAUST));
        assertEquals(CoolingUnitType.EXHAUST, unit(site, ROOM_01, SHARED_EXHAUST).type());
    }

    @Test
    void shouldControlAnExhaustUnitOnlyOneRoomDeclares() {
        DatacenterSiteCoordinator site = site();

        site.setRoomCoolingUnitEnabled(ROOM_02, ROOM_02_ONLY_EXHAUST, false);
        site.setRoomCoolingUnitEnabled(ROOM_01, ROOM_01_ONLY_EXHAUST, true);
        site.step();

        assertFalse(enabled(site, ROOM_02, ROOM_02_ONLY_EXHAUST));
        assertTrue(enabled(site, ROOM_01, ROOM_01_ONLY_EXHAUST));
    }

    // 5. A code absent in the target room but valid in another

    @Test
    void shouldRefuseACodeTheTargetRoomDoesNotDeclareEvenThoughAnotherRoomDoes() {
        DatacenterSiteCoordinator site = site();

        SiteOperationRejection rejection = refusalOf(site, ROOM_02, ROOM_01_ONLY_SUPPLY, true);

        assertEquals(SiteOperationReason.UNKNOWN_UNIT, rejection.reason());
        assertEquals(Optional.of(ROOM_02), rejection.room(), "the room the order named, not the other");
        assertEquals(Optional.of(ROOM_01_ONLY_SUPPLY), rejection.unitCode());
        assertEquals(SiteOperationKind.ROOM_COOLING_ENABLE, rejection.operation());

        // And the very same code is accepted by the room that does declare it.
        site.setRoomCoolingUnitEnabled(ROOM_01, ROOM_01_ONLY_SUPPLY, true);
        site.step();
        assertTrue(enabled(site, ROOM_01, ROOM_01_ONLY_SUPPLY));
    }

    @Test
    void shouldRefuseTheCodeOfTheOtherRoomInBothDirections() {
        DatacenterSiteCoordinator site = site();

        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ROOM_01, ROOM_02_ONLY_EXHAUST, true).reason());
        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ROOM_02, ROOM_01_ONLY_EXHAUST, true).reason());
    }

    // 6. Refusals, and the site going on afterwards

    @Test
    void shouldRefuseAnUnknownUnitAndGoOnAdvancing() {
        DatacenterSiteCoordinator site = site();
        site.step();
        boolean before = enabled(site, ROOM_01, SHARED_SUPPLY);

        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, ROOM_01, "SUPPLY-NOWHERE", true).reason());

        assertEquals(DatacenterSiteCoordinator.State.ACTIVE, site.state());
        assertTrue(site.lastFailure().isEmpty(), "a refusal is not a failed advance");
        assertTrue(site.lastOperationFailure().isEmpty(), "and not a failed operation either");
        assertEquals(2L, site.step().index(), "the site advances exactly as it would have");
        assertEquals(before, enabled(site, ROOM_01, SHARED_SUPPLY), "and nothing changed state");
    }

    @Test
    void shouldRefuseAMissingUnitCodeWhileStillNamingTheRoom() {
        DatacenterSiteCoordinator site = site();

        SiteOperationRejection rejection = refusalOf(site, ROOM_01, null, true);

        assertEquals(SiteOperationReason.MISSING_ARGUMENT, rejection.reason());
        assertEquals(Optional.of(ROOM_01), rejection.room());
        assertTrue(rejection.unitCode().isEmpty(), "absent is absent, not blank");
    }

    @Test
    void shouldRefuseACodeThatDiffersOnlyInCaseOrSpace() {
        DatacenterSiteCoordinator site = site();

        for (String spelling : List.of("supply-c01-c02", "Supply-C01-C02", " SUPPLY-C01-C02",
                "SUPPLY-C01-C02 "))
            assertEquals(SiteOperationReason.UNKNOWN_UNIT, refusalOf(site, ROOM_01, spelling, true).reason(),
                    "unit codes match exactly: " + spelling);
    }

    @Test
    void shouldRefuseADedicatedRackUnitCodeAsTheWrongFamily() {
        DatacenterSiteCoordinator site = site();

        SiteOperationRejection rejection = refusalOf(site, ROOM_01, "RACK-COOLING-C01-R01", true);

        assertEquals(SiteOperationReason.WRONG_UNIT_FAMILY, rejection.reason(),
                "the equipment exists, but not in the family the order addressed");
        assertEquals(Optional.of("RACK-COOLING-C01-R01"), rejection.unitCode());
    }

    @Test
    void shouldRefuseAnUnknownRoomWithoutLosingTheUnitTheOrderNamed() {
        DatacenterSiteCoordinator site = site();

        SiteOperationRejection rejection = refusalOf(site, new RoomCode("ROOM-99"), SHARED_SUPPLY, true);

        assertEquals(SiteOperationReason.UNKNOWN_ROOM, rejection.reason());
        assertEquals(Optional.of(new RoomCode("ROOM-99")), rejection.room());
        assertEquals(Optional.of(SHARED_SUPPLY), rejection.unitCode(),
                "the room did not resolve, which says nothing about the unit that was named");
        assertTrue(rejection.server().isEmpty(), "and this order named no server");
    }

    // 7. Publication: only a confirmed tick shows a new effect

    @Test
    void shouldCreateNoSnapshotWhenTheOrderIsGivenAtTheOrigin() {
        DatacenterSiteCoordinator site = site();

        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);

        assertEquals(DatacenterSiteCoordinator.State.READY, site.state(), "an order is not an advance");
        assertEquals(0L, site.lastCompletedTick().index());
        assertEquals(Optional.empty(), site.lastSnapshot(), "there is no snapshot of tick 0");

        assertEquals(1L, site.step().index());
        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY), "and tick 1 shows it");
    }

    @Test
    void shouldKeepTheLastPublicationUntilTheNextTickConfirms() {
        DatacenterSiteCoordinator site = site();
        site.step();
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        boolean before = enabled(site, ROOM_01, SHARED_SUPPLY);

        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, !before);
        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, false);

        assertSame(published, site.lastSnapshot().orElseThrow(),
                "the very instance tick 1 published, not a rebuilt equal one");
        assertEquals(1L, site.lastCompletedTick().index());
        assertEquals(before, enabled(site, ROOM_01, SHARED_SUPPLY),
                "and it still describes the tick it was taken for");

        site.step();
        assertEquals(!before, enabled(site, ROOM_01, SHARED_SUPPLY), "tick 2 is where the effect shows");
    }

    // 8. Isolation against a control run with the same seed

    @Test
    void shouldLeaveTheUntouchedRoomIdenticalToAControlRun() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();

        intervened.step();
        control.step();
        SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                "before any order, tick 1");

        intervened.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        for (int tick = 2; tick <= 4; tick++) {
            intervened.step();
            control.step();
            SingleRoomEquivalence.assertSameStep(capture(control, ROOM_02), capture(intervened, ROOM_02),
                    "the untouched room, tick " + tick);
        }

        assertTrue(enabled(intervened, ROOM_01, SHARED_SUPPLY), "while the named room did change");
        assertFalse(enabled(control, ROOM_01, SHARED_SUPPLY));
    }

    @Test
    void shouldChangeTheNamedRoomComparedWithItsOwnControl() {
        DatacenterSiteCoordinator intervened = site();
        DatacenterSiteCoordinator control = site();
        intervened.step();
        control.step();

        intervened.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        intervened.step();
        control.step();

        assertEquals(capture(control, ROOM_01).tickIndex(), capture(intervened, ROOM_01).tickIndex());
        assertThrows(AssertionError.class, () -> SingleRoomEquivalence.assertSameStep(
                capture(control, ROOM_01), capture(intervened, ROOM_01), "the named room, tick 2"),
                "putting a supply unit into service must be visible in the room it was given to");
    }

    // 9. The conventional thermal route

    @Test
    void shouldControlRoomCoolingOnTheConventionalThermalRoute() {
        DatacenterSiteCoordinator site = conventionalSite();
        RoomCode roomA = new RoomCode("ROOM-A");
        RoomCode roomB = new RoomCode("ROOM-B");
        site.step();
        assertFalse(enabled(site, roomA, "SUPPLY-01"), "the base room declares it disabled");

        site.setRoomCoolingUnitEnabled(roomA, "SUPPLY-01", true);
        site.step();

        assertTrue(enabled(site, roomA, "SUPPLY-01"), "the uncoupled route consumes the same controller");
        assertFalse(enabled(site, roomB, "SUPPLY-01"), "and the other room is untouched");
        assertTrue(capture(site, roomA).coupledThermalSnapshot().isEmpty(),
                "this really is the conventional route");
    }

    @Test
    void shouldRefuseARoomUnitCodeThatOnlyExistsInTheCoupledRouteFixture() {
        DatacenterSiteCoordinator site = conventionalSite();

        // No dedicated rack cooling exists at all on this route, so a rack code is simply unknown.
        assertEquals(SiteOperationReason.UNKNOWN_UNIT,
                refusalOf(site, new RoomCode("ROOM-A"), "RACK-COOLING-C01-R01", true).reason());
    }

    // 10. The guards cover the mutation, not only the resolution

    @Test
    void shouldRefuseTheOrderOnAClosedSiteWithoutChangingAnything() {
        DatacenterSiteCoordinator site = site();
        site.step();
        boolean before = enabled(site, ROOM_01, SHARED_SUPPLY);
        DatacenterSiteSnapshot published = site.lastSnapshot().orElseThrow();
        site.close();

        SiteOperationRejection rejection = refusalOf(site, ROOM_01, SHARED_SUPPLY, !before);

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE, rejection.reason(),
                "the reason says the site refused before resolving anything");
        assertEquals(Optional.of(ROOM_01), rejection.room(), "and both arguments survive the refusal");
        assertEquals(Optional.of(SHARED_SUPPLY), rejection.unitCode());
        assertSame(published, site.lastSnapshot().orElseThrow());
        assertEquals(before, enabled(site, ROOM_01, SHARED_SUPPLY), "and the unit kept its state");
    }

    @Test
    void shouldRefuseTheOrderOnASiteThatFailedToAdvance() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                new JsonDatacenterConfigLoader().loadSite(SCENARIO), STEP, RoomSeedPolicy.of(SEED),
                new SitePublicationObserver() {
                    @Override
                    public void beforeAssembly(com.cpz.sim.foundation.time.SimulationTick tick) {
                        throw new IllegalStateException("assembly refused");
                    }
                });
        assertThrows(DatacenterSiteCoordinationException.class, site::step);
        SiteStepFailure diagnosis = site.lastFailure().orElseThrow();

        assertEquals(SiteOperationReason.SITE_NOT_OPERABLE,
                refusalOf(site, ROOM_01, SHARED_SUPPLY, true).reason());

        assertSame(diagnosis, site.lastFailure().orElseThrow(), "no diagnosis was replaced");
        assertTrue(site.lastOperationFailure().isEmpty(), "and a refusal records none of its own");
        assertEquals(DatacenterSiteCoordinator.State.FAILED, site.state());
    }

    // 10. Restart discards the intervention

    @Test
    void shouldDiscardTheInterventionOnARestart() {
        DatacenterSiteCoordinator site = site();
        site.setRoomCoolingUnitEnabled(ROOM_01, SHARED_SUPPLY, true);
        site.setRoomCoolingUnitEnabled(ROOM_02, SHARED_SUPPLY, false);
        site.step();
        assertTrue(enabled(site, ROOM_01, SHARED_SUPPLY));

        site.restart();
        site.step();

        assertFalse(enabled(site, ROOM_01, SHARED_SUPPLY), "the declared initial state is back");
        assertTrue(enabled(site, ROOM_02, SHARED_SUPPLY));
        assertEquals(1L, site.lastCompletedTick().index(), "and the run starts again at tick 1");
    }
}

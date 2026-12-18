package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.health.ServerAlertReason;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.history.StepSnapshotDump;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ColumnOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.CoupledRoomThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshot;
import com.cpz.sim.datacenter.snapshot.HealthSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RoomAirTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.ServerGroupOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The structural contract of {@link DatacenterSiteSnapshot}.
 *
 * <p>Everything here is built from fixtures rather than from a running simulation, because what is
 * under test is the contract and not the physics: a site tick of 250 nanoseconds is a perfectly good
 * way of showing that the clock check does not truncate, and no datacenter needs to be simulated for
 * it. Real rooms, with their real captures, are exercised by
 * {@link DatacenterSiteSnapshotIntegrationTest}.
 *
 * @author CPZ
 */
class DatacenterSiteSnapshotTest {

    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");

    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final RoomCode ROOM_03 = new RoomCode("ROOM-03");
    private static final RoomCode UNDECLARED = new RoomCode("ROOM-99");

    private static final RackCode RACK_CODE = new RackCode("R01");
    private static final RackLocation RACK_LOCATION = new RackLocation("C01", RACK_CODE);

    private static final Duration MINUTE = Duration.ofMinutes(1);

    // ---------------------------------------------------------------- building

    @Test
    void shouldHoldTheCommonTickAndOneRoom() {
        SimulationTick tick = tick(3, MINUTE);
        DatacenterSimulationStepSnapshot step = step(tick, true);

        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(site(ROOM_01), tick, Map.of(ROOM_01, step));

        assertSame(tick, snapshot.tick());
        assertEquals(3L, snapshot.tick().index());
        assertEquals(Duration.ofMinutes(3), snapshot.tick().elapsedTime());
        assertEquals(MINUTE, snapshot.tick().deltaTime());
        assertEquals(Set.of(ROOM_01), snapshot.rooms().keySet());
        assertSame(step, snapshot.rooms().get(ROOM_01));
    }

    @Test
    void shouldHoldEveryRoomOfASiteInDeclarationOrder() {
        SimulationTick tick = tick(2, MINUTE);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        captures.put(ROOM_01, step(tick, true));
        captures.put(ROOM_02, step(tick, false));
        captures.put(ROOM_03, step(tick, true));

        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02, ROOM_03), tick, captures);

        assertEquals(List.of(ROOM_01, ROOM_02, ROOM_03), List.copyOf(snapshot.rooms().keySet()));
        assertEquals(3, snapshot.rooms().size());
    }

    @Test
    void shouldKeepDeclarationOrderWhateverOrderTheMapArrivesIn() {
        SimulationTick tick = tick(1, MINUTE);
        // Reversed insertion order, and a map that would otherwise impose its own ordering.
        Map<RoomCode, DatacenterSimulationStepSnapshot> reversed = new LinkedHashMap<>();
        reversed.put(ROOM_03, step(tick, true));
        reversed.put(ROOM_02, step(tick, true));
        reversed.put(ROOM_01, step(tick, true));
        Map<RoomCode, DatacenterSimulationStepSnapshot> sorted =
                new TreeMap<>((first, second) -> second.value().compareTo(first.value()));
        sorted.putAll(reversed);

        DatacenterSiteDefinition site = site(ROOM_01, ROOM_02, ROOM_03);

        assertEquals(List.of(ROOM_01, ROOM_02, ROOM_03),
                List.copyOf(DatacenterSiteSnapshot.of(site, tick, reversed).rooms().keySet()));
        assertEquals(List.of(ROOM_01, ROOM_02, ROOM_03),
                List.copyOf(DatacenterSiteSnapshot.of(site, tick, sorted).rooms().keySet()));
    }

    @Test
    void shouldFindARoomByCodeAndNothingElse() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSimulationStepSnapshot first = step(tick, true);
        DatacenterSimulationStepSnapshot second = step(tick, false);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick,
                Map.of(ROOM_01, first, ROOM_02, second));

        assertSame(first, snapshot.findRoom(ROOM_01).orElseThrow());
        assertSame(second, snapshot.findRoom(ROOM_02).orElseThrow());
        assertEquals(Optional.empty(), snapshot.findRoom(UNDECLARED));
        assertEquals("code cannot be null",
                assertThrows(NullPointerException.class, () -> snapshot.findRoom(null)).getMessage());
    }

    // ---------------------------------------------------------------- rejections

    @Test
    void shouldRejectNullArguments() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSiteDefinition site = site(ROOM_01);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = Map.of(ROOM_01, step(tick, true));

        assertEquals("site cannot be null", assertThrows(NullPointerException.class,
                () -> DatacenterSiteSnapshot.of(null, tick, captures)).getMessage());
        assertEquals("tick cannot be null", assertThrows(NullPointerException.class,
                () -> DatacenterSiteSnapshot.of(site, null, captures)).getMessage());
        assertEquals("capturesByRoom cannot be null", assertThrows(NullPointerException.class,
                () -> DatacenterSiteSnapshot.of(site, tick, null)).getMessage());
    }

    @Test
    void shouldRejectAnEmptyMap() {
        SimulationTick tick = tick(1, MINUTE);

        assertEquals("capturesByRoom cannot be empty", assertThrows(IllegalArgumentException.class,
                () -> DatacenterSiteSnapshot.of(site(ROOM_01), tick, Map.of())).getMessage());
    }

    @Test
    void shouldRejectANullKeyOrANullValue() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSiteDefinition site = site(ROOM_01);

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullKey = new HashMap<>();
        nullKey.put(null, step(tick, true));
        assertEquals("capturesByRoom cannot contain a null room code",
                assertThrows(NullPointerException.class,
                        () -> DatacenterSiteSnapshot.of(site, tick, nullKey)).getMessage());

        Map<RoomCode, DatacenterSimulationStepSnapshot> nullValue = new HashMap<>();
        nullValue.put(ROOM_01, null);
        assertEquals("capturesByRoom['ROOM-01'] cannot be null",
                assertThrows(NullPointerException.class,
                        () -> DatacenterSiteSnapshot.of(site, tick, nullValue)).getMessage());
    }

    @Test
    void shouldRejectAMissingRoom() {
        SimulationTick tick = tick(1, MINUTE);

        assertEquals("capturesByRoom is missing room 'ROOM-02'",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick,
                                Map.of(ROOM_01, step(tick, true)))).getMessage());
    }

    @Test
    void shouldRejectAnUndeclaredRoomEvenWhenTheSizeMatches() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSimulationStepSnapshot step = step(tick, true);

        // Same number of rooms as the site declares, but one of them is not its own.
        assertEquals("capturesByRoom is missing room 'ROOM-02'",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick,
                                Map.of(ROOM_01, step, UNDECLARED, step))).getMessage());

        // And an extra room on top of the declared ones is named as the intruder.
        assertEquals("capturesByRoom holds room 'ROOM-99', which the site does not declare",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                                Map.of(ROOM_01, step, UNDECLARED, step))).getMessage());
    }

    @Test
    void shouldRejectTheOriginOfTheSite() {
        SimulationTick origin = new SimulationTick(0L, Duration.ZERO, MINUTE);

        assertEquals("site snapshot requires a completed tick: expected an index of at least 1, found 0",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01), origin,
                                Map.of(ROOM_01, step(origin, true)))).getMessage());
    }

    @Test
    void shouldRejectATickThatIsOffTheFixedStepClock() {
        SimulationTick drifted = new SimulationTick(2L, Duration.ofMinutes(3), MINUTE);

        assertEquals("site tick is not on a fixed-step clock started at zero: expected elapsedTime PT2M"
                + " for index 2 and deltaTime PT1M, found PT3M",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01), drifted,
                                Map.of(ROOM_01, step(drifted, true)))).getMessage());
    }

    @Test
    void shouldReportAnOverflowingTickInsteadOfWrappingIt() {
        SimulationTick overflowing =
                new SimulationTick(Long.MAX_VALUE, Duration.ofSeconds(1), Duration.ofSeconds(2));

        IllegalArgumentException rejection = assertThrows(IllegalArgumentException.class,
                () -> DatacenterSiteSnapshot.of(site(ROOM_01), overflowing,
                        Map.of(ROOM_01, step(tick(1, MINUTE), true))));

        assertEquals("site tick cannot be verified: deltaTime PT2S multiplied by index"
                + " 9223372036854775807 overflows a Duration", rejection.getMessage());
        assertEquals(ArithmeticException.class, rejection.getCause().getClass());
    }

    @Test
    void shouldRejectARoomThatCapturedAnotherTick() {
        SimulationTick tick = tick(3, MINUTE);
        SimulationTick other = tick(2, MINUTE);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        captures.put(ROOM_01, step(tick, true));
        captures.put(ROOM_02, step(other, true));

        assertEquals("room 'ROOM-02' captured a different tick: expected index 3, found 2",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick, captures))
                        .getMessage());
    }

    @Test
    void shouldRejectARoomWhoseElapsedTimeDisagrees() {
        SimulationTick tick = tick(2, MINUTE);
        // Locally valid step: its own index and elapsed seconds agree with each other, but not with
        // the common tick, so only the site-wide comparison can catch it.
        DatacenterSimulationStepSnapshot drifted = step(2L, 119.0, true);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        captures.put(ROOM_01, step(tick, true));
        captures.put(ROOM_02, drifted);

        assertEquals("room 'ROOM-02' captured a different elapsed time: expected 120.0 s, found 119.0 s",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick, captures))
                        .getMessage());
    }

    // ---------------------------------------------------------------- time precision

    @Test
    void shouldAcceptAFractionalStepOfOneAndAHalfSeconds() {
        SimulationTick tick = tick(4, Duration.ofMillis(1500));

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                Map.of(ROOM_01, step(tick, true)));

        assertEquals(Duration.ofSeconds(6), snapshot.tick().elapsedTime());
        assertEquals(6.0, snapshot.tick().elapsedSeconds());
        assertEquals(6.0, snapshot.rooms().get(ROOM_01).elapsedSeconds());
    }

    @Test
    void shouldNotTruncateAStepShorterThanAMillisecond() {
        SimulationTick tick = tick(3, Duration.ofNanos(250));
        assertEquals(0L, tick.deltaTime().toMillis(), "the fixture must be below a millisecond");
        assertEquals(0L, tick.elapsedTime().toMillis(), "and so must its total");

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                Map.of(ROOM_01, step(tick, true)));
        assertEquals(Duration.ofNanos(750), snapshot.tick().elapsedTime());
        assertEquals(7.5E-7, snapshot.tick().elapsedSeconds());

        // A total that is wrong by 250 ns is rejected, although both totals truncate to 0 ms.
        SimulationTick wrong = new SimulationTick(3L, Duration.ofNanos(1000), Duration.ofNanos(250));
        assertEquals(0L, wrong.elapsedTime().toMillis());
        assertEquals("site tick is not on a fixed-step clock started at zero: expected elapsedTime"
                + " PT0.00000075S for index 3 and deltaTime PT0.00000025S, found PT0.000001S",
                assertThrows(IllegalArgumentException.class,
                        () -> DatacenterSiteSnapshot.of(site(ROOM_01), wrong,
                                Map.of(ROOM_01, step(wrong, true)))).getMessage());
    }

    // ---------------------------------------------------------------- deep immutability

    @Test
    void shouldIgnoreLaterChangesToTheMapItWasGiven() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSimulationStepSnapshot first = step(tick, true);
        DatacenterSimulationStepSnapshot second = step(tick, false);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        captures.put(ROOM_01, first);
        captures.put(ROOM_02, second);

        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(site(ROOM_01, ROOM_02), tick, captures);
        String whenBuilt = dump(snapshot);

        captures.put(ROOM_01, second);
        captures.remove(ROOM_02);
        captures.put(UNDECLARED, first);
        captures.clear();

        assertEquals(whenBuilt, dump(snapshot));
        assertEquals(List.of(ROOM_01, ROOM_02), List.copyOf(snapshot.rooms().keySet()));
        assertSame(first, snapshot.rooms().get(ROOM_01));
        assertSame(second, snapshot.rooms().get(ROOM_02));
    }

    @Test
    void shouldRefuseEveryAttemptToChangeTheExposedMap() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSimulationStepSnapshot step = step(tick, true);
        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(site(ROOM_01), tick, Map.of(ROOM_01, step));
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = snapshot.rooms();
        String whenBuilt = dump(snapshot);

        assertThrows(UnsupportedOperationException.class, () -> rooms.put(UNDECLARED, step));
        assertThrows(UnsupportedOperationException.class, () -> rooms.remove(ROOM_01));
        assertThrows(UnsupportedOperationException.class, rooms::clear);
        assertThrows(UnsupportedOperationException.class, () -> rooms.putIfAbsent(UNDECLARED, step));
        assertThrows(UnsupportedOperationException.class, () -> rooms.keySet().remove(ROOM_01));
        assertThrows(UnsupportedOperationException.class, () -> rooms.values().clear());
        assertThrows(UnsupportedOperationException.class, () -> rooms.entrySet().clear());
        Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry = rooms.entrySet().iterator().next();
        assertThrows(UnsupportedOperationException.class, () -> entry.setValue(step));
        Iterator<Map.Entry<RoomCode, DatacenterSimulationStepSnapshot>> iterator =
                rooms.entrySet().iterator();
        iterator.next();
        assertThrows(UnsupportedOperationException.class, iterator::remove);

        assertEquals(whenBuilt, dump(snapshot));
    }

    @Test
    void shouldRefuseEveryAttemptToChangeTheCollectionsInsideACapture() {
        SimulationTick tick = tick(1, MINUTE);
        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                Map.of(ROOM_01, step(tick, true)));
        DatacenterSimulationStepSnapshot step = snapshot.rooms().get(ROOM_01);
        String whenBuilt = dump(snapshot);

        assertThrows(UnsupportedOperationException.class,
                () -> step.energySnapshot().servers().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.temperatureSnapshot().servers().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.healthSnapshot().servers().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.healthSnapshot().servers().getFirst().alertReasons()
                        .add(ServerAlertReason.HIGH_TEMPERATURE));
        assertThrows(UnsupportedOperationException.class,
                () -> step.operationalSnapshot().racks().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.operationalSnapshot().columns().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.operationalSnapshot().serverGroups().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.coolingSnapshot().orElseThrow().units().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> step.coolingSnapshot().orElseThrow().zones().clear());

        assertEquals(whenBuilt, dump(snapshot));
    }

    @Test
    void shouldIgnoreLaterChangesToTheListsACaptureWasBuiltFrom() {
        SimulationTick tick = tick(1, MINUTE);
        List<ServerEnergySnapshot> servers = new ArrayList<>(List.of(serverEnergy()));
        EnergyConsumptionSnapshot energy =
                new EnergyConsumptionSnapshot(1L, 60.0, 300.0, 50.0, servers);
        DatacenterSimulationStepSnapshot step = new DatacenterSimulationStepSnapshot(energy,
                temperature(1L, 60.0), health(1L, 60.0), Optional.empty(), operational(1L, 60.0),
                Optional.empty());
        DatacenterSiteSnapshot snapshot =
                DatacenterSiteSnapshot.of(site(ROOM_01), tick, Map.of(ROOM_01, step));
        String whenBuilt = dump(snapshot);

        servers.clear();
        servers.add(serverEnergy());
        servers.add(serverEnergy());

        assertEquals(1, snapshot.rooms().get(ROOM_01).energySnapshot().servers().size());
        assertEquals(whenBuilt, dump(snapshot));
    }

    @Test
    void shouldKeepAbsencesAndLegitimateNaNOfTheUncoupledRoute() {
        SimulationTick tick = tick(1, MINUTE);

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                Map.of(ROOM_01, step(tick, false)));
        DatacenterSimulationStepSnapshot step = snapshot.rooms().get(ROOM_01);

        assertEquals(Optional.empty(), step.coolingSnapshot());
        assertEquals(Optional.empty(), step.coupledThermalSnapshot());
        assertEquals(Optional.empty(), step.rackCoolingSnapshot());
        assertEquals(Optional.empty(), step.facilityEnergySnapshot());
        assertEquals(Optional.empty(), step.operationalSnapshot().roomAirSnapshot());
        assertFalse(step.hasAnyCoolingSnapshot());
        assertTrue(Double.isNaN(step.operationalSnapshot().coolingPowerWatts()));
        assertTrue(Double.isNaN(step.operationalSnapshot().totalFacilityPowerWatts()));
        assertTrue(Double.isNaN(step.operationalSnapshot().pue()));
        assertTrue(step.globalCoolingCapacityUtilization().isEmpty());
    }

    @Test
    void shouldKeepTheCoupledRouteComplete() {
        SimulationTick tick = tick(1, MINUTE);

        DatacenterSiteSnapshot snapshot = DatacenterSiteSnapshot.of(site(ROOM_01), tick,
                Map.of(ROOM_01, step(tick, true)));
        DatacenterSimulationStepSnapshot step = snapshot.rooms().get(ROOM_01);

        assertTrue(step.hasCoolingSnapshot());
        assertTrue(step.coupledThermalSnapshot().isPresent());
        assertTrue(step.operationalSnapshot().roomAirSnapshot().isPresent());
        assertEquals(Set.of("HA01"), step.operationalSnapshot().serverGroups().keySet());
        // This fixture declares no dedicated rack unit, and that absence is kept as an absence.
        assertEquals(Optional.empty(), step.rackCoolingSnapshot());
        assertEquals(Optional.empty(), step.facilityEnergySnapshot());
    }

    // ---------------------------------------------------------------- fixtures

    /** Dumps the tick and every room of a site snapshot, in order and field by field. */
    private static String dump(DatacenterSiteSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        builder.append(StepSnapshotDump.of("tick", snapshot.tick()));
        snapshot.rooms().forEach((code, step) ->
                builder.append(StepSnapshotDump.of("room[" + code.value() + "]", step)));
        return builder.toString();
    }

    private static SimulationTick tick(long index, Duration step) {
        return new SimulationTick(index, step.multipliedBy(index), step);
    }

    private static DatacenterSiteDefinition site(RoomCode... codes) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(COMPOSITION);
        return new DatacenterSiteDefinition("fixture site",
                Arrays.stream(codes).map(code -> room(base, code)).toList());
    }

    private static RoomScopedDatacenterDefinition room(DatacenterDefinition base, RoomCode code) {
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code.value(), code.value()),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()));
    }

    private static DatacenterSimulationStepSnapshot step(SimulationTick tick, boolean coupled) {
        return step(tick.index(), tick.elapsedSeconds(), coupled);
    }

    private static DatacenterSimulationStepSnapshot step(long tickIndex, double elapsedSeconds,
            boolean coupled) {
        Optional<CoolingSnapshot> cooling =
                coupled ? Optional.of(cooling(tickIndex)) : Optional.empty();
        Optional<CoupledRoomThermalSnapshot> thermal =
                coupled ? Optional.of(thermal(tickIndex, elapsedSeconds)) : Optional.empty();
        DatacenterOperationalSnapshot operational = coupled
                ? operationalWithRoomAir(tickIndex, elapsedSeconds, thermal.orElseThrow().roomAir())
                : operational(tickIndex, elapsedSeconds);
        return new DatacenterSimulationStepSnapshot(energy(tickIndex, elapsedSeconds),
                temperature(tickIndex, elapsedSeconds), health(tickIndex, elapsedSeconds), cooling,
                operational, thermal);
    }

    private static EnergyConsumptionSnapshot energy(long tickIndex, double elapsedSeconds) {
        return new EnergyConsumptionSnapshot(tickIndex, elapsedSeconds, 300.0, 50.0,
                List.of(serverEnergy()));
    }

    private static ServerEnergySnapshot serverEnergy() {
        return new ServerEnergySnapshot("srv-01", "C01", RACK_CODE, "S01", HardwareStatus.OK, 0.50,
                100.0f, 500.0f, 300.0f);
    }

    private static TemperatureSnapshot temperature(long tickIndex, double elapsedSeconds) {
        return new TemperatureSnapshot(tickIndex, elapsedSeconds, 24.0,
                List.of(new ServerTemperatureSnapshot("srv-01", "C01", RACK_CODE, "S01",
                        HardwareStatus.OK, 0.50, 300.0, 42.0)));
    }

    private static HealthSnapshot health(long tickIndex, double elapsedSeconds) {
        return new HealthSnapshot(tickIndex, elapsedSeconds,
                List.of(new ServerHealthSnapshot("srv-01", "C01", RACK_CODE, "S01", HardwareStatus.OK,
                        Set.of(ServerAlertReason.HIGH_TEMPERATURE), 0.50, 42.0)));
    }

    private static CoolingSnapshot cooling(long tickIndex) {
        return new CoolingSnapshot(tickIndex,
                List.of(new CoolingUnitSnapshot("SUPPLY-01", CoolingUnitType.SUPPLY, true, 2.0, 1000.0)),
                List.of(new CoolingZoneSnapshot("ZONE-01", 300.0, 1000.0, 300.0, 0.0, 2.0, 2.0, 18.0,
                        28.0, 0.05)));
    }

    private static CoupledRoomThermalSnapshot thermal(long tickIndex, double elapsedSeconds) {
        return new CoupledRoomThermalSnapshot(
                new RoomAirTemperatureSnapshot(tickIndex, elapsedSeconds, 24.0),
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
    }

    private static DatacenterOperationalSnapshot operational(long tickIndex, double elapsedSeconds) {
        return new DatacenterOperationalSnapshot(tickIndex, elapsedSeconds,
                Map.of(RACK_LOCATION, rack()), Map.of("C01", column()), 24.0, Optional.of(RACK_LOCATION),
                42.0, 0.50, 100.0, 500.0, 300.0, Double.NaN, Double.NaN, Double.NaN);
    }

    private static DatacenterOperationalSnapshot operationalWithRoomAir(long tickIndex,
            double elapsedSeconds, RoomAirTemperatureSnapshot roomAir) {
        return new DatacenterOperationalSnapshot(tickIndex, elapsedSeconds,
                Map.of(RACK_LOCATION, rack()), Map.of("C01", column()), Map.of("HA01", group()), 24.0,
                Optional.of(RACK_LOCATION), 42.0, 0.50, 100.0, 500.0, 300.0, Double.NaN, Double.NaN,
                Double.NaN, Optional.of(roomAir));
    }

    private static RackOperationalSnapshot rack() {
        return new RackOperationalSnapshot(RACK_LOCATION, 1, 1, 100.0, 500.0, 300.0, 42.0, 42.0, 0.50);
    }

    private static ColumnOperationalSnapshot column() {
        return new ColumnOperationalSnapshot("C01", 1, 1, 100.0, 500.0, 300.0, 42.0, 0.50);
    }

    private static ServerGroupOperationalSnapshot group() {
        return new ServerGroupOperationalSnapshot("HA01", 1, 1, 100.0, 500.0, 300.0, 42.0, 0.50, 42.0,
                Optional.of(new ServerLocation("C01", RACK_CODE, "S01")));
    }
}

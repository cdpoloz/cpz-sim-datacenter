package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The site aggregate of MS05d over real sessions, on two sites.
 *
 * <p>Nothing here is a fixture, and nothing is mocked. Both sites are advanced by real
 * {@link RoomSimulationSession}s built by {@link DatacenterSiteSessionFactory}, and every figure
 * compared comes from a capture those sessions produced.
 *
 * <ul>
 *   <li>The <b>checked-in two-room site</b>, whose rooms both run the coupled route and deliberately
 *       repeat rack locations and column codes, so an aggregate that deduplicated by location or
 *       took a figure from the wrong room would come out visibly wrong.</li>
 *   <li>A <b>mixed-route site</b> built in memory from a checked-in valid room: one room coupled,
 *       with room cooling and a dedicated rack unit, and one room with room cooling only — no
 *       coupling, no rack unit and therefore no electrical ledger. That is the shape in which the
 *       site keeps a usable PUE and has no accumulated cooling energy at all.</li>
 * </ul>
 *
 * <p>Every expectation is computed in the test from what the rooms themselves publish, with the
 * arithmetic written out, and never by calling an aggregator or
 * {@code coolingCapacityTotals()} a second time. Where an oracle adds two terms it agrees with the
 * compensated sum exactly, because the carried term of a two-term sum folds back into the same
 * {@code double}; where it adds more, it is compared within {@link #SUMMATION_TOLERANCE}.
 *
 * @author CPZ
 */
class DatacenterSiteOperationalIntegrationTest {

    private static final Path SITE = Path.of("data", "config", "datacenter-multiroom.json");
    private static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    private static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 20261217L;

    /** The two rooms of the mixed-route site, built in memory from a checked-in valid room. */
    private static final RoomCode MIXED_COUPLED = new RoomCode("ROOM-COUPLED");
    private static final RoomCode MIXED_UNCOUPLED = new RoomCode("ROOM-UNCOUPLED");

    /**
     * How far two equally valid summation orders of the same finite values may differ, relatively.
     *
     * <p>The aggregators add room totals with a compensated sum; the oracles below add the same
     * figures in their own order with plain {@code +}. Both are correct, and they can disagree by a
     * few units in the last place — about {@code 2e-16} relative. {@code 1e-9} is six orders of
     * magnitude above that and still far below any real discrepancy: the smallest quantity compared
     * here is around {@code 4000 W}, so this tolerance is about {@code 4e-6 W}, which no mistake in
     * what is summed could hide behind.
     */
    private static final double SUMMATION_TOLERANCE = 1.0e-9;

    private static DatacenterSiteDefinition site() {
        return new JsonDatacenterConfigLoader().loadSite(SITE);
    }

    private static Map<RoomCode, RoomSimulationSession> sessions(DatacenterSiteDefinition site) {
        return new DatacenterSiteSessionFactory().create(site, STEP, RoomSeedPolicy.of(SEED));
    }

    private static SimulationTick siteTick(long index) {
        return new SimulationTick(index, STEP.multipliedBy(index), STEP);
    }

    /** Advances every room once, then captures every room, which is the order a coordinator uses. */
    private static DatacenterSiteSnapshot advanceAndCapture(DatacenterSiteDefinition site,
            Map<RoomCode, RoomSimulationSession> sessions, long index) {
        sessions.values().forEach(RoomSimulationSession::step);
        Map<RoomCode, DatacenterSimulationStepSnapshot> captures = new LinkedHashMap<>();
        sessions.forEach((code, session) -> captures.put(code, session.captureCurrentStep()));
        return DatacenterSiteSnapshot.of(site, siteTick(index), captures);
    }

    @Test
    void shouldAggregateTheRealSiteIntoFiguresItsOwnRoomsAccountFor() {
        DatacenterSiteDefinition site = site();
        DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions(site), 1);

        DatacenterOperationalSnapshot first = snapshot.rooms().get(ROOM_01).operationalSnapshot();
        DatacenterOperationalSnapshot second = snapshot.rooms().get(ROOM_02).operationalSnapshot();
        SiteOperationalSnapshot aggregate = snapshot.operational();

        // Electricity, added by hand from what each room publishes.
        assertEquals(first.idleItPowerWatts() + second.idleItPowerWatts(),
                aggregate.electrical().idleItPowerWatts());
        assertEquals(first.maxItPowerWatts() + second.maxItPowerWatts(),
                aggregate.electrical().maxItPowerWatts());
        assertEquals(first.currentItPowerWatts() + second.currentItPowerWatts(),
                aggregate.electrical().currentItPowerWatts());
        assertEquals(first.coolingPowerWatts() + second.coolingPowerWatts(),
                aggregate.electrical().coolingPowerWatts());
        assertEquals(aggregate.electrical().currentItPowerWatts()
                        + aggregate.electrical().coolingPowerWatts(),
                aggregate.electrical().totalFacilityPowerWatts());
        assertEquals(aggregate.electrical().totalFacilityPowerWatts()
                        / aggregate.electrical().currentItPowerWatts(),
                aggregate.electrical().pue());

        // Accumulated energy comes from the energy snapshot on every route, and the ledger for cooling.
        assertEquals(snapshot.rooms().get(ROOM_01).energySnapshot().consumedEnergyWh()
                        + snapshot.rooms().get(ROOM_02).energySnapshot().consumedEnergyWh(),
                aggregate.electrical().consumedItEnergyWh());
        assertEquals(first.consumedCoolingEnergyWh() + second.consumedCoolingEnergyWh(),
                aggregate.electrical().consumedCoolingEnergyWh());

        // Servers, weighted by each room's own online count.
        long firstOnline = onlineOf(first);
        long secondOnline = onlineOf(second);
        assertEquals(installedOf(first) + installedOf(second),
                aggregate.servers().installedServerCount());
        assertEquals(firstOnline + secondOnline, aggregate.servers().onlineServerCount());
        assertTrue(aggregate.servers().hasOnlineServers(), "this scenario really does run servers");
        assertEquals((first.averageOnlineServerTemperatureCelsius() * firstOnline
                        + second.averageOnlineServerTemperatureCelsius() * secondOnline)
                        / (firstOnline + secondOnline),
                aggregate.servers().averageOnlineServerTemperatureCelsius());
        assertEquals((first.totalItUtilization() * firstOnline
                        + second.totalItUtilization() * secondOnline) / (firstOnline + secondOnline),
                aggregate.servers().totalItUtilization());

        // Thermal capacity, from the one shared calculation each room publishes.
        var firstTotals = first.coolingCapacityTotals().orElseThrow();
        var secondTotals = second.coolingCapacityTotals().orElseThrow();
        assertEquals(firstTotals.usedWatts() + secondTotals.usedWatts(),
                aggregate.cooling().usedCoolingCapacityWatts().orElseThrow());
        assertEquals(firstTotals.availableWatts() + secondTotals.availableWatts(),
                aggregate.cooling().availableCoolingCapacityWatts().orElseThrow());
        assertEquals(aggregate.cooling().usedCoolingCapacityWatts().orElseThrow()
                        / aggregate.cooling().availableCoolingCapacityWatts().orElseThrow(),
                aggregate.cooling().coolingCapacityUtilization().orElseThrow());
    }

    @Test
    void shouldNotAverageTheRoomsOwnRatiosForEitherQuotient() {
        DatacenterSiteDefinition site = site();
        DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions(site), 1);
        DatacenterOperationalSnapshot first = snapshot.rooms().get(ROOM_01).operationalSnapshot();
        DatacenterOperationalSnapshot second = snapshot.rooms().get(ROOM_02).operationalSnapshot();

        // The rooms of this site are unequal, so a mean of their ratios is a different number.
        double meanPue = (first.pue() + second.pue()) / 2.0;
        double meanUtilization = (first.globalCoolingCapacityUtilization().orElseThrow()
                + second.globalCoolingCapacityUtilization().orElseThrow()) / 2.0;

        assertTrue(first.currentItPowerWatts() != second.currentItPowerWatts(),
                "the two rooms must really differ for this test to mean anything");
        assertTrue(snapshot.operational().electrical().pue() != meanPue,
                "the site PUE is a quotient of sums, not a mean of the rooms' own");
        assertTrue(snapshot.operational().cooling().coolingCapacityUtilization().orElseThrow()
                        != meanUtilization,
                "and so is the site's capacity utilization");
    }

    @Test
    void shouldCountBothRoomsAlthoughTheyRepeatTheSameRackLocations() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions, 1);

        Set<RackLocation> first = snapshot.rooms().get(ROOM_01).operationalSnapshot().racks().keySet();
        Set<RackLocation> second = snapshot.rooms().get(ROOM_02).operationalSnapshot().racks().keySet();
        Set<RackLocation> shared = first.stream().filter(second::contains).collect(Collectors.toSet());

        assertFalse(shared.isEmpty(), "the checked-in site really does repeat rack locations");
        assertEquals(installedOf(snapshot.rooms().get(ROOM_01).operationalSnapshot())
                        + installedOf(snapshot.rooms().get(ROOM_02).operationalSnapshot()),
                snapshot.operational().servers().installedServerCount(),
                "both rooms' racks are counted, not deduplicated into one");
        assertTrue(snapshot.operational().servers().installedServerCount()
                > installedOf(snapshot.rooms().get(ROOM_01).operationalSnapshot()));
    }

    @Test
    void shouldKeepTheAggregateOfARetainedStepWhileTheSimulationRunsOn() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);

        DatacenterSiteSnapshot retained = advanceAndCapture(site, sessions, 1);
        String whenTaken = dump(retained.operational());

        // Advance the same sessions several more steps, and then rebuild them from scratch.
        for (long index = 2; index <= 5; index++) advanceAndCapture(site, sessions, index);
        Map<RoomCode, RoomSimulationSession> rebuilt = sessions(site);
        advanceAndCapture(site, rebuilt, 1);

        assertEquals(whenTaken, dump(retained.operational()),
                "a retained site step keeps describing the step it was taken from");
        assertEquals(1L, retained.tick().index());
    }

    @Test
    void shouldReproduceTheWholeRunFromTheSameInputs() {
        DatacenterSiteDefinition site = site();

        List<String> firstRun = new ArrayList<>();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        for (long index = 1; index <= 4; index++)
            firstRun.add(dump(advanceAndCapture(site, sessions, index).operational()));

        List<String> secondRun = new ArrayList<>();
        Map<RoomCode, RoomSimulationSession> replayed = sessions(site);
        for (long index = 1; index <= 4; index++)
            secondRun.add(dump(advanceAndCapture(site, replayed, index).operational()));

        assertEquals(firstRun, secondRun, "same site, same seed, same aggregate at every step");
        assertEquals(4, firstRun.size());
        assertTrue(firstRun.stream().distinct().count() > 1,
                "and the run really does move, so equality is not trivially true");
    }

    @Test
    void shouldKeepTwoRunsOfTheSameSiteFromInfluencingEachOther() {
        DatacenterSiteDefinition site = site();
        Map<RoomCode, RoomSimulationSession> left = sessions(site);
        Map<RoomCode, RoomSimulationSession> right = sessions(site);

        DatacenterSiteSnapshot leftFirst = advanceAndCapture(site, left, 1);
        String leftWhenTaken = dump(leftFirst.operational());

        // Run the other site far ahead of this one.
        for (long index = 1; index <= 6; index++) advanceAndCapture(site, right, index);

        assertEquals(leftWhenTaken, dump(leftFirst.operational()));
        // And the other site, at its own first step, agreed with this one.
        Map<RoomCode, RoomSimulationSession> third = sessions(site);
        assertEquals(leftWhenTaken, dump(advanceAndCapture(site, third, 1).operational()));
    }

    @Test
    void shouldCarryTheCoupledRouteOfThisScenarioWhole() {
        DatacenterSiteDefinition site = site();
        DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions(site), 1);

        for (DatacenterSimulationStepSnapshot step : snapshot.rooms().values()) {
            assertTrue(step.hasCoolingSnapshot());
            assertTrue(step.hasRackCoolingSnapshot());
            assertTrue(step.facilityEnergySnapshot().isPresent());
        }
        SiteOperationalSnapshot aggregate = snapshot.operational();
        assertTrue(aggregate.electrical().hasCoolingPower());
        assertTrue(aggregate.electrical().hasAccumulatedCoolingEnergy());
        assertTrue(aggregate.cooling().hasCapacity());
        assertTrue(aggregate.servers().hasOnlineServers());
        assertEquals(Optional.empty(), snapshot.findRoom(new RoomCode("ROOM-99")));
    }

    // ------------------------------------------------------------ mixed routes

    /**
     * A site of two real rooms on different routes, built in memory from a checked-in valid room.
     *
     * <p>Both rooms are the second room of {@code datacenter-multiroom.json}, whose cooling units
     * start enabled and therefore report real electrical power and real allocated capacity. One
     * keeps that room's coupled thermal pipeline and its dedicated rack unit; the other drops both,
     * which is what makes it uncoupled — {@code rackCooling} requires {@code roomAirTemperature},
     * and without the coupled owner there is no electrical ledger either.
     *
     * <p>No distributed JSON is edited: the definition is read and re-scoped in memory.
     */
    private static DatacenterSiteDefinition mixedRouteSite() {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().loadSite(SITE)
                .rooms().get(1).definition();
        return new DatacenterSiteDefinition("mixed routes site", List.of(
                reScoped(base, MIXED_COUPLED, true),
                reScoped(base, MIXED_UNCOUPLED, false)));
    }

    /** The same room under another code, with or without its coupled thermal pipeline. */
    private static RoomScopedDatacenterDefinition reScoped(DatacenterDefinition base, RoomCode code,
            boolean coupled) {
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(
                base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code.value(), code.value()),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy()));
    }

    @Test
    void shouldAggregateTwoRealSessionsOnDifferentRoutesOverConsecutiveTicks() {
        DatacenterSiteDefinition site = mixedRouteSite();
        Map<RoomCode, RoomSimulationSession> sessions = sessions(site);
        assertEquals(2, sessions.size(), "the mixed site runs two real sessions");

        for (long tick = 1; tick <= 2; tick++) {
            DatacenterSiteSnapshot snapshot = advanceAndCapture(site, sessions, tick);
            String at = " at tick " + tick;

            DatacenterSimulationStepSnapshot coupled = snapshot.findRoom(MIXED_COUPLED)
                    .orElseThrow(() -> new AssertionError("ROOM-COUPLED is missing from the site"));
            DatacenterSimulationStepSnapshot uncoupled = snapshot.findRoom(MIXED_UNCOUPLED)
                    .orElseThrow(() -> new AssertionError("ROOM-UNCOUPLED is missing from the site"));

            // ---- what each room contributes, by room code -------------------
            assertRoomContributes(coupled, MIXED_COUPLED, at);
            assertRoomContributes(uncoupled, MIXED_UNCOUPLED, at);

            assertTrue(coupled.coupledThermalSnapshot().isPresent(),
                    "ROOM-COUPLED must run the coupled thermal pipeline" + at);
            assertTrue(coupled.rackCoolingSnapshot().isPresent(),
                    "ROOM-COUPLED must capture its dedicated rack cooling" + at);
            assertTrue(coupled.facilityEnergySnapshot().isPresent(),
                    "ROOM-COUPLED must keep the facility electrical ledger" + at);

            assertTrue(uncoupled.coupledThermalSnapshot().isEmpty(),
                    "ROOM-UNCOUPLED must not be thermally coupled" + at);
            assertTrue(uncoupled.rackCoolingSnapshot().isEmpty(),
                    "ROOM-UNCOUPLED must have no dedicated rack cooling" + at);
            assertTrue(uncoupled.facilityEnergySnapshot().isEmpty(),
                    "ROOM-UNCOUPLED must keep no facility ledger, which is what makes the site's"
                            + " accumulated cooling energy absent" + at);

            // ---- the common tick --------------------------------------------
            assertEquals(tick, snapshot.tick().index(), "site tick index" + at);
            assertEquals(STEP.multipliedBy(tick), snapshot.tick().elapsedTime(), "site elapsed" + at);
            for (Map.Entry<RoomCode, DatacenterSimulationStepSnapshot> entry : snapshot.rooms().entrySet()) {
                assertEquals(tick, entry.getValue().tickIndex(),
                        "room " + entry.getKey().value() + " must stand on the common tick index" + at);
                assertEquals(snapshot.tick().elapsedSeconds(), entry.getValue().elapsedSeconds(),
                        "room " + entry.getKey().value() + " must stand on the common elapsed time" + at);
            }

            SiteOperationalSnapshot aggregate = snapshot.operational();

            // ---- electricity, from the local captures ------------------------
            double expectedItWatts = coupled.operationalSnapshot().currentItPowerWatts()
                    + uncoupled.operationalSnapshot().currentItPowerWatts();
            // Room units and the dedicated rack unit, each counted once and only once.
            double expectedCoolingWatts = roomUnitsElectricalWatts(coupled)
                    + rackUnitsElectricalWatts(coupled)
                    + roomUnitsElectricalWatts(uncoupled)
                    + rackUnitsElectricalWatts(uncoupled);
            double expectedTotalWatts = expectedItWatts + expectedCoolingWatts;

            assertClose(expectedItWatts, aggregate.electrical().currentItPowerWatts(),
                    "site IT power" + at);
            assertClose(expectedCoolingWatts, aggregate.electrical().coolingPowerWatts(),
                    "site cooling power, room units plus rack units, counted once" + at);
            assertClose(expectedTotalWatts, aggregate.electrical().totalFacilityPowerWatts(),
                    "site facility power" + at);
            assertClose(expectedTotalWatts / expectedItWatts, aggregate.electrical().pue(),
                    "site PUE as the quotient of the two sums" + at);

            double expectedItEnergyWh = coupled.energySnapshot().consumedEnergyWh()
                    + uncoupled.energySnapshot().consumedEnergyWh();
            assertClose(expectedItEnergyWh, aggregate.electrical().consumedItEnergyWh(),
                    "site accumulated IT energy, from both rooms' energy snapshots" + at);

            assertTrue(Double.isNaN(aggregate.electrical().consumedCoolingEnergyWh()),
                    "accumulated cooling energy must be absent: ROOM-UNCOUPLED keeps no ledger" + at);
            assertTrue(Double.isNaN(aggregate.electrical().consumedFacilityEnergyWh()),
                    "and so must the accumulated facility total" + at);
            assertTrue(Double.isNaN(aggregate.electrical().energyPue()),
                    "and so must the energy PUE" + at);
            assertFalse(aggregate.electrical().hasAccumulatedCoolingEnergy(), "absence is explicit" + at);
            // The coupled room does keep its own ledger, so the absence is the other room's.
            assertTrue(coupled.facilityEnergySnapshot().orElseThrow().consumedCoolingEnergyWh() >= 0.0,
                    "ROOM-COUPLED's own accumulated cooling energy is known" + at);

            // ---- thermal capacity, from zones and equipment ------------------
            double expectedUsedWatts = zoneUsedWatts(coupled) + rackActualCoolingWatts(coupled)
                    + zoneUsedWatts(uncoupled) + rackActualCoolingWatts(uncoupled);
            double expectedAvailableWatts = zoneAvailableWatts(coupled) + rackNominalCoolingWatts(coupled)
                    + zoneAvailableWatts(uncoupled) + rackNominalCoolingWatts(uncoupled);

            assertTrue(aggregate.cooling().hasCapacity(),
                    "both rooms captured room cooling, so the site has a capacity" + at);
            assertClose(expectedUsedWatts, aggregate.cooling().usedCoolingCapacityWatts().orElseThrow(),
                    "site used thermal capacity" + at);
            assertClose(expectedAvailableWatts,
                    aggregate.cooling().availableCoolingCapacityWatts().orElseThrow(),
                    "site available thermal capacity" + at);
            assertClose(expectedUsedWatts / expectedAvailableWatts,
                    aggregate.cooling().coolingCapacityUtilization().orElseThrow(),
                    "site capacity utilization as the quotient of the two sums" + at);

            // Leaving the uncoupled room out would change the available total, so it really is in.
            double coupledOnlyAvailable = zoneAvailableWatts(coupled) + rackNominalCoolingWatts(coupled);
            assertTrue(expectedAvailableWatts > coupledOnlyAvailable,
                    "ROOM-UNCOUPLED must add available capacity of its own: site="
                            + expectedAvailableWatts + " W, coupled room alone=" + coupledOnlyAvailable
                            + " W" + at);
            assertClose(zoneAvailableWatts(uncoupled),
                    expectedAvailableWatts - coupledOnlyAvailable,
                    "and that contribution is exactly its zones'" + at);
        }
    }

    /** Everything both rooms must contribute, whatever route they are on. */
    private static void assertRoomContributes(DatacenterSimulationStepSnapshot room, RoomCode code,
            String at) {
        String who = "room " + code.value();
        DatacenterOperationalSnapshot operational = room.operationalSnapshot();

        assertTrue(operational.currentItPowerWatts() > 0.0,
                who + " must draw IT power, found " + operational.currentItPowerWatts() + " W" + at);
        assertTrue(operational.coolingPowerWatts() > 0.0,
                who + " must draw electrical cooling power, found " + operational.coolingPowerWatts()
                        + " W" + at);
        assertTrue(room.energySnapshot().consumedEnergyWh() > 0.0,
                who + " must have consumed IT energy, found " + room.energySnapshot().consumedEnergyWh()
                        + " Wh" + at);
        assertTrue(operational.roomCoolingSnapshot().isPresent(),
                who + " must capture its room cooling" + at);
        assertTrue(zoneAvailableWatts(room) > 0.0,
                who + " must have positive available zone capacity, found " + zoneAvailableWatts(room)
                        + " W" + at);
    }

    /** Electrical power of the room cooling units, which is not capacity. */
    private static double roomUnitsElectricalWatts(DatacenterSimulationStepSnapshot room) {
        return room.operationalSnapshot().roomCoolingSnapshot()
                .map(cooling -> {
                    double watts = 0.0;
                    for (CoolingUnitSnapshot unit : cooling.units())
                        watts += unit.currentElectricalPowerWatts();
                    return watts;
                }).orElse(0.0);
    }

    /** Electrical power of the dedicated rack cooling units, counted apart from the room's. */
    private static double rackUnitsElectricalWatts(DatacenterSimulationStepSnapshot room) {
        return room.rackCoolingSnapshot().map(rack -> {
            double watts = 0.0;
            for (RackCoolingUnitThermalSnapshot unit : rack.units())
                watts += unit.currentElectricalPowerWatts();
            return watts;
        }).orElse(0.0);
    }

    /** Heat the room's zones removed, summed from the zones themselves. */
    private static double zoneUsedWatts(DatacenterSimulationStepSnapshot room) {
        return zoneWatts(room, true);
    }

    /** Capacity allocated to the room's zones, summed from the zones themselves. */
    private static double zoneAvailableWatts(DatacenterSimulationStepSnapshot room) {
        return zoneWatts(room, false);
    }

    private static double zoneWatts(DatacenterSimulationStepSnapshot room, boolean used) {
        Optional<CoolingSnapshot> cooling = room.operationalSnapshot().roomCoolingSnapshot();
        if (cooling.isEmpty()) return 0.0;
        double watts = 0.0;
        for (CoolingZoneSnapshot zone : cooling.orElseThrow().zones())
            watts += used ? zone.usedCoolingCapacityWatts() : zone.availableCoolingCapacityWatts();
        return watts;
    }

    /** Heat the dedicated rack units actually extracted. */
    private static double rackActualCoolingWatts(DatacenterSimulationStepSnapshot room) {
        return rackCoolingWatts(room, true);
    }

    /** Enabled nominal capacity of the dedicated rack units, which is what they make available. */
    private static double rackNominalCoolingWatts(DatacenterSimulationStepSnapshot room) {
        return rackCoolingWatts(room, false);
    }

    private static double rackCoolingWatts(DatacenterSimulationStepSnapshot room, boolean actual) {
        Optional<RackCoolingSnapshot> rack = room.rackCoolingSnapshot();
        if (rack.isEmpty()) return 0.0;
        double watts = 0.0;
        for (RackCoolingUnitThermalSnapshot unit : rack.orElseThrow().units())
            watts += actual ? unit.actualCoolingPowerWatts() : unit.equipment().currentCoolingPowerWatts();
        return watts;
    }

    /** Compares against an oracle summed in the test's own order; see {@link #SUMMATION_TOLERANCE}. */
    private static void assertClose(double expected, double actual, String what) {
        assertEquals(expected, actual, Math.abs(expected) * SUMMATION_TOLERANCE,
                what + ": expected " + expected + ", found " + actual);
    }

    private static long installedOf(DatacenterOperationalSnapshot room) {
        return room.racks().values().stream()
                .mapToLong(RackOperationalSnapshot::installedServerCount).sum();
    }

    private static long onlineOf(DatacenterOperationalSnapshot room) {
        return room.racks().values().stream()
                .mapToLong(RackOperationalSnapshot::onlineServerCount).sum();
    }

    /** The whole aggregate as raw bits, so two runs compare exactly. */
    private static String dump(SiteOperationalSnapshot site) {
        StringBuilder bits = new StringBuilder();
        for (double field : new double[]{
                site.electrical().idleItPowerWatts(), site.electrical().maxItPowerWatts(),
                site.electrical().currentItPowerWatts(), site.electrical().coolingPowerWatts(),
                site.electrical().totalFacilityPowerWatts(), site.electrical().pue(),
                site.electrical().consumedItEnergyWh(), site.electrical().consumedCoolingEnergyWh(),
                site.electrical().consumedFacilityEnergyWh(), site.electrical().energyPue(),
                site.servers().averageOnlineServerTemperatureCelsius(),
                site.servers().totalItUtilization()})
            bits.append(Long.toHexString(Double.doubleToRawLongBits(field))).append(' ');
        bits.append(site.servers().installedServerCount()).append(' ')
                .append(site.servers().onlineServerCount()).append(' ')
                .append(site.servers().offlineServerCount()).append(' ');
        site.cooling().usedCoolingCapacityWatts()
                .ifPresent(value -> bits.append(Double.doubleToRawLongBits(value)).append(' '));
        site.cooling().availableCoolingCapacityWatts()
                .ifPresent(value -> bits.append(Double.doubleToRawLongBits(value)).append(' '));
        site.cooling().coolingCapacityUtilization()
                .ifPresent(value -> bits.append(Double.doubleToRawLongBits(value)).append(' '));
        return bits.toString();
    }
}

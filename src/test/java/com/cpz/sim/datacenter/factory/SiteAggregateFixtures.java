package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.cooling.CoolingUnitType;
import com.cpz.sim.datacenter.cooling.HeatRejectionDestination;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.snapshot.ColumnOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingUnitSnapshot;
import com.cpz.sim.datacenter.snapshot.CoolingZoneSnapshot;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshot;
import com.cpz.sim.datacenter.snapshot.FacilityEnergySnapshot;
import com.cpz.sim.datacenter.snapshot.HealthSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingSnapshot;
import com.cpz.sim.datacenter.snapshot.RackCoolingUnitThermalSnapshot;
import com.cpz.sim.datacenter.snapshot.RackOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.RoomAirTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerGroupOperationalSnapshot;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshot;

import com.cpz.sim.foundation.time.SimulationTick;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Room captures built to order, for the site aggregators of MS05d.
 *
 * <p>These are fixtures, not simulations. A site aggregator reads the published figures of a room's
 * {@link DatacenterSimulationStepSnapshot} and nothing else, so what a test needs is a room that
 * publishes exactly the figures the test is about — including the ones a real run would make hard
 * to reach, such as a room drawing no IT power at all, or two rooms whose totals overflow a
 * {@code double}. Real rooms, with their real physics, are exercised by the integration tests.
 *
 * <p>Every capture built here is a genuine {@link DatacenterSimulationStepSnapshot}: it goes
 * through the same constructors, and therefore the same validations, as one taken from a running
 * session. Nothing is mocked and no validation is weakened to make a fixture possible.
 *
 * @author CPZ
 */
final class SiteAggregateFixtures {

    static final RoomCode ROOM_01 = new RoomCode("ROOM-01");
    static final RoomCode ROOM_02 = new RoomCode("ROOM-02");
    static final RoomCode ROOM_03 = new RoomCode("ROOM-03");

    static final RackCode RACK_CODE = new RackCode("R01");
    static final RackLocation RACK_LOCATION = new RackLocation("C01", RACK_CODE);

    /** Ambient air of the fixtures, in degrees Celsius. Finite, and never a result under test. */
    static final double AMBIENT_CELSIUS = 24.0;

    private SiteAggregateFixtures() {
        throw new AssertionError("SiteAggregateFixtures is not instantiable");
    }

    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");

    /** The step of the default fixture tick, which every capture built here stands on. */
    static final Duration MINUTE = Duration.ofMinutes(1);

    /** Starts a room capture whose published figures the caller sets one by one. */
    static RoomStep room() {
        return new RoomStep();
    }

    /** The tick a fixed-step site clock of one minute, started at zero, reaches after {@code index}. */
    static SimulationTick minuteTick(long index) {
        return new SimulationTick(index, MINUTE.multipliedBy(index), MINUTE);
    }

    /**
     * A site declaring exactly these rooms, in exactly this order.
     *
     * <p>The order given is the declaration order, whatever it is alphabetically, because that is
     * what a site snapshot orders its rooms by and what the aggregators traverse.
     */
    static DatacenterSiteDefinition siteDefinition(RoomCode... codes) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(COMPOSITION);
        return new DatacenterSiteDefinition("fixture site",
                Arrays.stream(codes).map(code -> scopedRoom(base, code)).toList());
    }

    private static RoomScopedDatacenterDefinition scopedRoom(DatacenterDefinition base, RoomCode code) {
        return new RoomScopedDatacenterDefinition(new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(code.value(), code.value()),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()));
    }

    /** Collects captures into a map that keeps the order they were added in. */
    static Map<RoomCode, DatacenterSimulationStepSnapshot> site(Object... codesAndSteps) {
        if (codesAndSteps.length % 2 != 0)
            throw new IllegalArgumentException("site() takes alternating room codes and captures");
        Map<RoomCode, DatacenterSimulationStepSnapshot> rooms = new LinkedHashMap<>();
        for (int index = 0; index < codesAndSteps.length; index += 2)
            rooms.put((RoomCode) codesAndSteps[index],
                    (DatacenterSimulationStepSnapshot) codesAndSteps[index + 1]);
        return rooms;
    }

    /**
     * One room capture under construction.
     *
     * <p>The defaults describe the plainest room there is: one completed tick of a minute, no IT
     * power, no cooling of any kind and no electrical ledger. Each method replaces one aspect of
     * it, so a test states only what it is actually about.
     */
    static final class RoomStep {

        private long tickIndex = 1L;
        private double elapsedSeconds = 60.0;
        private double idleItPowerWatts = 0.0;
        private double maxItPowerWatts = 0.0;
        private double currentItPowerWatts = 0.0;
        /** {@code NaN} is the absence of cooling electrical power, exactly as a room publishes it. */
        private double coolingPowerWatts = Double.NaN;
        private double consumedItEnergyWh = 0.0;
        /** {@code NaN} mirrors {@link #consumedItEnergyWh} into the ledger instead of diverging. */
        private double ledgerItEnergyWh = Double.NaN;
        /** {@code NaN} means the room keeps no facility ledger at all. */
        private double roomCoolingEnergyWh = Double.NaN;
        private double rackCoolingEnergyWh = 0.0;
        /** Split of {@link #coolingPowerWatts} into real captures; {@code NaN} means no capture. */
        private double capturedRoomCoolingPowerWatts = Double.NaN;
        private double capturedRackCoolingPowerWatts = Double.NaN;
        private double capturedRackActualCoolingPowerWatts = 0.0;
        /** Thermal capacity of the room capture: used and allocated by its zone, enabled by its unit. */
        private double roomUsedCoolingWatts = 30_000.0;
        private double roomAvailableCoolingWatts = 40_000.0;
        private double roomEnabledCoolingWatts = 50_000.0;
        /** Enabled nominal capacity of the rack unit, which is what it contributes as available. */
        private double rackNominalCoolingWatts = 60_000.0;
        private int installedServerCount = 0;
        private int onlineServerCount = 0;
        private double onlineTemperatureCelsius = Double.NaN;
        private double onlineUtilization = Double.NaN;
        private double ambientCelsius = AMBIENT_CELSIUS;
        private double roomAirCelsius = Double.NaN;
        private final Map<String, ServerGroupOperationalSnapshot> declaredGroups =
                new LinkedHashMap<>();
        private boolean mirrorIntoColumnAndGroup = false;

        private RoomStep() {
        }

        /** Places the capture on a completed tick. */
        RoomStep tick(long index, double elapsed) {
            this.tickIndex = index;
            this.elapsedSeconds = elapsed;
            return this;
        }

        /** Publishes the three IT power figures of the room. */
        RoomStep itPower(double idle, double max, double current) {
            this.idleItPowerWatts = idle;
            this.maxItPowerWatts = max;
            this.currentItPowerWatts = current;
            return this;
        }

        /** Publishes the electrical power of cooling; leaving it unset keeps it absent. */
        RoomStep coolingPower(double watts) {
            this.coolingPowerWatts = watts;
            return this;
        }

        /** Publishes the IT energy the room has accumulated, which every room always reports. */
        RoomStep itEnergy(double wh) {
            this.consumedItEnergyWh = wh;
            return this;
        }

        /**
         * Makes the ledger disagree with the energy snapshot about accumulated IT energy.
         *
         * <p>Nothing cross-checks the two, which is precisely why a site aggregate must take IT
         * energy from the energy snapshot on every route and never from the ledger.
         */
        RoomStep ledgerItEnergy(double wh) {
            this.ledgerItEnergyWh = wh;
            return this;
        }

        /** Gives the room a facility ledger with the accumulated cooling energy it reports. */
        RoomStep coolingEnergy(double roomWh, double rackWh) {
            this.roomCoolingEnergyWh = roomWh;
            this.rackCoolingEnergyWh = rackWh;
            return this;
        }

        /**
         * Backs the room's cooling power with real room and rack captures that split it.
         *
         * <p>The rack unit also removes heat and burns the tick's joules, so a total that read
         * thermal extraction or integrated energy instead of electrical power would come out
         * visibly different.
         *
         * @param roomWatts electrical power of the room units
         * @param rackWatts electrical power of the dedicated rack unit
         * @param rackActualCoolingWatts heat the rack unit actually removes, which is not electricity
         */
        RoomStep coolingCaptures(double roomWatts, double rackWatts, double rackActualCoolingWatts) {
            this.capturedRoomCoolingPowerWatts = roomWatts;
            this.capturedRackCoolingPowerWatts = rackWatts;
            this.capturedRackActualCoolingPowerWatts = rackActualCoolingWatts;
            return this;
        }

        /**
         * Gives the room a room cooling capture with the thermal capacity it is to report.
         *
         * @param electricalWatts electrical power of the room units, which is not capacity
         * @param usedWatts heat the zone removed
         * @param availableWatts capacity allocated to the zone
         * @param enabledWatts nominal capacity of the enabled unit the allocation is checked against
         */
        RoomStep roomCoolingCapacity(double electricalWatts, double usedWatts, double availableWatts,
                double enabledWatts) {
            this.capturedRoomCoolingPowerWatts = electricalWatts;
            this.roomUsedCoolingWatts = usedWatts;
            this.roomAvailableCoolingWatts = availableWatts;
            this.roomEnabledCoolingWatts = enabledWatts;
            return this;
        }

        /**
         * Gives the room a dedicated rack cooling capture with the thermal capacity it is to report.
         *
         * @param electricalWatts electrical power of the rack unit, which is not capacity
         * @param actualCoolingWatts heat the unit actually removed, its contribution to used
         * @param nominalCoolingWatts enabled nominal capacity, its contribution to available
         */
        RoomStep rackCoolingCapacity(double electricalWatts, double actualCoolingWatts,
                double nominalCoolingWatts) {
            this.capturedRackCoolingPowerWatts = electricalWatts;
            this.capturedRackActualCoolingPowerWatts = actualCoolingWatts;
            this.rackNominalCoolingWatts = nominalCoolingWatts;
            return this;
        }

        /** Installs servers in the room's single rack, with the online figures they report. */
        RoomStep servers(int installed, int online, double temperatureCelsius, double utilization) {
            this.installedServerCount = installed;
            this.onlineServerCount = online;
            this.onlineTemperatureCelsius = temperatureCelsius;
            this.onlineUtilization = utilization;
            return this;
        }

        /** Sets the room's ambient air, which a room without online servers reports as its average. */
        RoomStep ambient(double celsius) {
            this.ambientCelsius = celsius;
            return this;
        }

        /**
         * Gives the solved room air a reading of its own, apart from the configured ambient one.
         *
         * <p>Left unset, the two agree, which is what every caller before MS06b assumed.
         *
         * @param celsius what the room air model solved
         * @return this builder
         */
        RoomStep roomAir(double celsius) {
            this.roomAirCelsius = celsius;
            return this;
        }

        /**
         * Also publishes the same servers as a column and as a server group.
         *
         * <p>Columns and groups are other views of the very same racks, so a site total that added
         * them to the racks would count every server three times.
         */
        RoomStep alsoAsColumnAndGroup() {
            this.mirrorIntoColumnAndGroup = true;
            return this;
        }

        /**
         * Publishes one server group of the capture, with figures of its own.
         *
         * <p>Groups added this way replace the single mirrored group entirely, and they are
         * published in the order they are added, which is how a test can tell declared order from
         * alphabetical order.
         *
         * @param code                            the group's code
         * @param installed                       servers it holds
         * @param online                          servers of those that are online
         * @param averageOnlineTemperatureCelsius mean over the online ones, ignored when none are
         * @param maximumTemperatureCelsius       max over the installed ones, ignored when none are
         * @param currentPowerWatts               power it draws
         * @return this builder
         */
        RoomStep group(String code, int installed, int online,
                double averageOnlineTemperatureCelsius, double maximumTemperatureCelsius,
                double currentPowerWatts) {
            declaredGroups.put(code, new ServerGroupOperationalSnapshot(
                    code, installed, online, 0.0, currentPowerWatts, currentPowerWatts,
                    online == 0 ? Double.NaN : averageOnlineTemperatureCelsius,
                    online == 0 ? Double.NaN : 0.5,
                    installed == 0 ? Double.NaN : maximumTemperatureCelsius,
                    installed == 0
                            ? Optional.empty()
                            : Optional.of(new ServerLocation("C01", RACK_CODE, "S01"))));
            return this;
        }

        /** Builds the capture, through the same constructors a running session would use. */
        DatacenterSimulationStepSnapshot build() {
            boolean hasRoomCapture = !Double.isNaN(capturedRoomCoolingPowerWatts);
            boolean hasRackCapture = !Double.isNaN(capturedRackCoolingPowerWatts);
            boolean hasCaptures = hasRoomCapture || hasRackCapture;
            Optional<CoolingSnapshot> roomCooling = hasRoomCapture
                    ? Optional.of(roomCoolingCapture())
                    : Optional.empty();
            Optional<RackCoolingSnapshot> rackCooling = hasRackCapture
                    ? Optional.of(rackCoolingCapture())
                    : Optional.empty();
            Optional<RoomAirTemperatureSnapshot> roomAir = hasCaptures
                    ? Optional.of(new RoomAirTemperatureSnapshot(tickIndex, elapsedSeconds,
                            Double.isNaN(roomAirCelsius) ? ambientCelsius : roomAirCelsius))
                    : Optional.empty();
            Optional<FacilityEnergySnapshot> ledger = Double.isNaN(roomCoolingEnergyWh)
                    ? Optional.empty()
                    : Optional.of(ledger());

            double totalFacilityPowerWatts = Double.isNaN(coolingPowerWatts)
                    ? Double.NaN
                    : currentItPowerWatts + coolingPowerWatts;
            double pue = Double.isNaN(coolingPowerWatts) || currentItPowerWatts == 0.0
                    ? Double.NaN
                    : totalFacilityPowerWatts / currentItPowerWatts;

            DatacenterOperationalSnapshot operational = new DatacenterOperationalSnapshot(
                    tickIndex,
                    elapsedSeconds,
                    racks(hasRackCapture),
                    columns(hasRackCapture),
                    serverGroups(hasRackCapture),
                    onlineServerCount == 0 ? ambientCelsius : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? Optional.empty() : Optional.of(RACK_LOCATION),
                    onlineServerCount == 0 ? Double.NaN : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? Double.NaN : onlineUtilization,
                    idleItPowerWatts,
                    maxItPowerWatts,
                    currentItPowerWatts,
                    coolingPowerWatts,
                    totalFacilityPowerWatts,
                    pue,
                    roomAir,
                    rackCooling,
                    ledger,
                    roomCooling
            );

            return new DatacenterSimulationStepSnapshot(
                    new EnergyConsumptionSnapshot(tickIndex, elapsedSeconds, currentItPowerWatts,
                            consumedItEnergyWh, List.of()),
                    new TemperatureSnapshot(tickIndex, elapsedSeconds, ambientCelsius, List.of()),
                    new HealthSnapshot(tickIndex, elapsedSeconds, List.of()),
                    roomCooling,
                    operational,
                    Optional.empty()
            );
        }

        /** The room's racks: one rack whenever a rack capture or an installed server needs it. */
        private Map<RackLocation, RackOperationalSnapshot> racks(boolean hasRackCapture) {
            if (!hasRackCapture && installedServerCount == 0) return Map.of();
            return Map.of(RACK_LOCATION, new RackOperationalSnapshot(
                    RACK_LOCATION,
                    installedServerCount,
                    onlineServerCount,
                    idleItPowerWatts,
                    maxItPowerWatts,
                    currentItPowerWatts,
                    onlineServerCount == 0 ? Double.NaN : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? ambientCelsius : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? Double.NaN : onlineUtilization
            ));
        }

        /** The same servers seen as a column, when the test asks for that second view. */
        private Map<String, ColumnOperationalSnapshot> columns(boolean hasRackCapture) {
            if (!mirrorIntoColumnAndGroup || (!hasRackCapture && installedServerCount == 0)) return Map.of();
            return Map.of("C01", new ColumnOperationalSnapshot(
                    "C01",
                    installedServerCount,
                    onlineServerCount,
                    idleItPowerWatts,
                    maxItPowerWatts,
                    currentItPowerWatts,
                    onlineServerCount == 0 ? Double.NaN : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? Double.NaN : onlineUtilization
            ));
        }

        /** The same servers seen as a server group, when the test asks for that third view. */
        private Map<String, ServerGroupOperationalSnapshot> serverGroups(boolean hasRackCapture) {
            if (!declaredGroups.isEmpty()) return Map.copyOf(declaredGroups);
            if (!mirrorIntoColumnAndGroup || (!hasRackCapture && installedServerCount == 0)) return Map.of();
            return Map.of("HA01", new ServerGroupOperationalSnapshot(
                    "HA01",
                    installedServerCount,
                    onlineServerCount,
                    idleItPowerWatts,
                    maxItPowerWatts,
                    currentItPowerWatts,
                    onlineServerCount == 0 ? Double.NaN : onlineTemperatureCelsius,
                    onlineServerCount == 0 ? Double.NaN : onlineUtilization,
                    installedServerCount == 0 ? Double.NaN : ambientCelsius,
                    installedServerCount == 0
                            ? Optional.empty()
                            : Optional.of(new ServerLocation("C01", RACK_CODE, "S01"))
            ));
        }

        /** The electrical ledger, whose powers must agree with what the room publishes. */
        private FacilityEnergySnapshot ledger() {
            // Whatever a capture does not account for belongs to the room side, so the ledger's two
            // origins always add up to the cooling power the room publishes.
            double rackPowerWatts = Double.isNaN(capturedRackCoolingPowerWatts)
                    ? 0.0
                    : capturedRackCoolingPowerWatts;
            double roomPowerWatts = Double.isNaN(capturedRoomCoolingPowerWatts)
                    ? coolingPowerWatts - rackPowerWatts
                    : capturedRoomCoolingPowerWatts;
            return new FacilityEnergySnapshot(
                    tickIndex,
                    elapsedSeconds,
                    Double.isNaN(ledgerItEnergyWh) ? consumedItEnergyWh : ledgerItEnergyWh,
                    roomCoolingEnergyWh,
                    rackCoolingEnergyWh,
                    currentItPowerWatts,
                    roomPowerWatts,
                    rackPowerWatts
            );
        }

        /** Room units and one zone, carrying the room half of the cooling electrical power. */
        private CoolingSnapshot roomCoolingCapture() {
            return new CoolingSnapshot(
                    tickIndex,
                    List.of(new CoolingUnitSnapshot("SUPPLY-01", CoolingUnitType.SUPPLY, true, 2.0,
                            capturedRoomCoolingPowerWatts, roomEnabledCoolingWatts,
                            capturedRoomCoolingPowerWatts)),
                    List.of(new CoolingZoneSnapshot("ZONE-01", roomUsedCoolingWatts,
                            roomAvailableCoolingWatts, roomUsedCoolingWatts, 0.0,
                            2.0, 2.0, 18.0, 28.0, 0.05))
            );
        }

        /** One dedicated rack unit, carrying the rack half of the cooling electrical power. */
        private RackCoolingSnapshot rackCoolingCapture() {
            double electricalJoules = capturedRackCoolingPowerWatts * elapsedSeconds;
            double removedJoules = capturedRackActualCoolingPowerWatts * elapsedSeconds;
            return new RackCoolingSnapshot(tickIndex, elapsedSeconds, List.of(
                    new RackCoolingUnitThermalSnapshot(
                            new CoolingUnitSnapshot("RACK-01", CoolingUnitType.RACK, true, 1.0,
                                    capturedRackCoolingPowerWatts, rackNominalCoolingWatts,
                                    capturedRackCoolingPowerWatts),
                            RACK_LOCATION,
                            HeatRejectionDestination.ROOM,
                            ambientCelsius,
                            capturedRackActualCoolingPowerWatts,
                            0.0,
                            electricalJoules,
                            removedJoules,
                            removedJoules + electricalJoules,
                            0.0,
                            removedJoules,
                            0.0
                    )));
        }
    }
}

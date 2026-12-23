package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.HealthSystemOptionsDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.definition.TemperatureSystemOptionsDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerThermalProtection;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Rooms shaped for the availability and thermal-recovery cases of MS07d.
 *
 * <p>Every one of them is a variant of the checked-in
 * {@code src/test/resources/datacenter/composition-datacenter.json}: only the server models, the
 * thermal constants, the health thresholds, the declared statuses, the layout or the input mode
 * change, and each variant changes exactly what the case it serves needs. Nothing here advances,
 * captures or asserts; it only builds definitions.
 *
 * @author CPZ
 */
final class SiteServerFixtures {

    static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    private SiteServerFixtures() {
        throw new AssertionError("SiteServerFixtures is a static helper and is not instantiable");
    }

    static DatacenterDefinition base() {
        return new JsonDatacenterConfigLoader().load(BASE);
    }

    /** The same body under another room code, so two rooms can repeat every local position. */
    static DatacenterDefinition asRoom(DatacenterDefinition definition, String roomCode) {
        return new DatacenterDefinition(definition.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        definition.layout().hotAisles(), definition.layout().racks()),
                definition.serverModels(), definition.servers(), definition.temperature(),
                definition.health(), definition.cooling(), definition.dataInputMode(),
                definition.powerInputGranularity(), definition.temperatureInputGranularity(),
                definition.roomAirTemperature(), definition.rackCooling(), definition.alertPolicy());
    }

    static DatacenterSiteDefinition siteOf(String name, DatacenterDefinition... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (DatacenterDefinition room : rooms) scoped.add(new RoomScopedDatacenterDefinition(room));
        return new DatacenterSiteDefinition(name, scoped);
    }

    /** Replaces every model's thermal constants and protection, keeping the rest of the model. */
    static List<ServerModelDefinition> models(DatacenterDefinition definition, double capacity,
            double dissipation, ServerThermalProtection protection) {
        List<ServerModelDefinition> models = new ArrayList<>();
        for (ServerModelDefinition model : definition.serverModels())
            models.add(new ServerModelDefinition(model.modelCode(), model.manufacturer(), model.model(),
                    model.idlePowerWatts(), model.maxPowerWatts(), capacity, dissipation, protection));
        return List.copyOf(models);
    }

    /** The published health of one position of one room, at the last confirmed tick. */
    static ServerHealthSnapshot health(DatacenterSiteCoordinator site, RoomCode room,
            ServerLocation location) {
        return site.lastSnapshot().orElseThrow().rooms().get(room).healthSnapshot().servers().stream()
                .filter(server -> server.column().equals(location.column())
                        && server.rackCode().equals(location.rackCode())
                        && server.slot().equals(location.slot()))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "room " + room.value() + " published no server at " + location.code()));
    }

    /**
     * A room whose servers start hot and cool below the alert threshold while staying above the
     * clear threshold, so that from tick 2 the alert is held by <b>hysteresis</b> alone.
     *
     * <p>That is what makes "powering on an operating server must not erase its alert" observable:
     * an order that went through {@code OFFLINE} would clear the alert reasons, and the next tick
     * would publish {@code OK} because the temperature is no longer above the alert threshold.
     * Thermal protection is left out of this variant so that only health is in play.
     */
    static DatacenterDefinition alertingRoom(String roomCode) {
        DatacenterDefinition base = base();
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                models(base, 12000.0, 200.0, null), base.servers(),
                new TemperatureSystemOptionsDefinition(24.0, 40.0, 12000.0, 200.0),
                new HealthSystemOptionsDefinition(
                        new com.cpz.sim.datacenter.config.definition.HealthThresholdDefinition(0.95, 0.90),
                        new com.cpz.sim.datacenter.config.definition.HealthThresholdDefinition(33.0, 15.0)),
                base.cooling(), base.dataInputMode(), base.powerInputGranularity(),
                base.temperatureInputGranularity(), base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    /** The base room with the given position declared {@code OFFLINE} from the configuration. */
    static DatacenterDefinition roomWithInitiallyOffline(String roomCode, ServerLocation offline) {
        DatacenterDefinition base = base();
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : base.servers()) {
            boolean target = server.column().equals(offline.column())
                    && server.rackCode().equals(offline.rackCode().value())
                    && server.slot().equals(offline.slot());
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), target ? "OFFLINE" : server.status(), server.role(),
                    server.workloadFactor()));
        }
        return asRoom(new DatacenterDefinition(base.name(), base.layout(), base.serverModels(),
                List.copyOf(servers), base.temperature(), base.health(), base.cooling(),
                base.dataInputMode(), base.powerInputGranularity(), base.temperatureInputGranularity(),
                base.roomAirTemperature(), base.rackCooling(), base.alertPolicy()), roomCode);
    }

    /** The base room driven by rack power, so a rack shares its power across its online servers. */
    static DatacenterDefinition rackPowerDrivenRoom(String roomCode) {
        DatacenterDefinition base = base();
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(), base.cooling(),
                DatacenterDataInputMode.POWER_DRIVEN, PowerInputGranularity.RACK,
                base.temperatureInputGranularity(), base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }

    /** The base room on observed telemetry, the one mode that installs no protection controller. */
    static DatacenterDefinition temperatureDrivenRoom(String roomCode) {
        DatacenterDefinition base = base();
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                models(base, 12000.0, 12.0, protection(29.0, 28.0, 27.0, 27.0, 0.0,
                        com.cpz.sim.datacenter.model.ThermalRestartPolicy.AUTOMATIC)),
                base.servers(),
                new TemperatureSystemOptionsDefinition(24.0, 30.0, 12000.0, 12.0),
                base.health(), base.cooling(), DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                base.powerInputGranularity(), TemperatureInputGranularity.RACK, null, null,
                base.alertPolicy());
    }

    static ServerThermalProtection protection(double shutdown, double throttle, double throttleRecovery,
            double restart, double minimumShutdownSeconds,
            com.cpz.sim.datacenter.model.ThermalRestartPolicy policy) {
        return new ServerThermalProtection(true, throttle, throttleRecovery, 0.4, shutdown, restart,
                minimumShutdownSeconds, policy, 5.0);
    }

    /**
     * A room whose servers are shut down by protection on the very first tick, and whose recovery
     * is governed by exactly the thresholds given.
     *
     * <p>The servers start at 40 °C with a thermal time constant of 60 s, and the shutdown
     * threshold is below their initial temperature, so the controller trips at tick 1 before any
     * input has run. Afterwards they cool fast enough for the temperature condition to be decided
     * within a handful of ticks, which is what lets temperature and minimum time be separated.
     */
    static DatacenterDefinition thermalRoom(String roomCode, ServerThermalProtection protection) {
        DatacenterDefinition base = base();
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                models(base, 2000.0, 200.0, protection), base.servers(),
                new TemperatureSystemOptionsDefinition(24.0, 30.0, 2000.0, 200.0),
                base.health(), base.cooling(), base.dataInputMode(), base.powerInputGranularity(),
                base.temperatureInputGranularity(), base.roomAirTemperature(), base.rackCooling(),
                base.alertPolicy());
    }
}

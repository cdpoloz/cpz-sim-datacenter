package com.cpz.sim.datacenter.config.definition;

import com.cpz.sim.datacenter.health.ServerAlertPolicy;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.ServerRole;

import java.util.List;

/**
 * In-memory definition fixtures for the room and site definition tests.
 *
 * <p>They declare identities only: no fixture is meant to pass the physical
 * configuration validator, which these records deliberately do not run.
 *
 * @author CPZ
 */
final class RoomDefinitionFixtures {

    private RoomDefinitionFixtures() {
    }

    /** Racks and servers shared by every fixture, so two rooms repeat the same local locations. */
    static DatacenterLayoutDefinition layout(RoomDefinition room) {
        return new DatacenterLayoutDefinition(
                room,
                List.of(new HotAisleDefinition("HA01", List.of("C01"))),
                List.of(new RackDefinition("R01", "C01", "ROW-01", List.of("S01", "S02")))
        );
    }

    static List<ServerModelDefinition> serverModels() {
        return List.of(new ServerModelDefinition("SRV-DEMO-001", "CPZ", "Demo Server", 100.0f, 300.0f));
    }

    static List<ServerDefinition> servers() {
        return List.of(new ServerDefinition("C01", "R01", "S01", "SRV-DEMO-001", "OK",
                ServerRole.GENERAL_PURPOSE, 1.0f));
    }

    /** Definition whose layout declares {@code roomCode}; a {@code null} code is kept as declared. */
    static DatacenterDefinition withRoomCode(String name, String roomCode, String roomName) {
        return minimal(name, layout(new RoomDefinition(roomCode, roomName)));
    }

    /** Definition whose layout declares no room metadata at all. */
    static DatacenterDefinition withoutRoom(String name) {
        return minimal(name, layout(null));
    }

    private static DatacenterDefinition minimal(String name, DatacenterLayoutDefinition layout) {
        return new DatacenterDefinition(name, layout, serverModels(), servers());
    }

    /**
     * Definition carrying a non-default value in every optional component, so an
     * adaptation that silently dropped one would be detected.
     */
    static DatacenterDefinition fullyPopulated(String name, RoomDefinition room) {
        return new DatacenterDefinition(
                name,
                layout(room),
                serverModels(),
                servers(),
                new TemperatureSystemOptionsDefinition(21.5, 32.5, 4321.0, 7.5),
                new HealthSystemOptionsDefinition(
                        new HealthThresholdDefinition(0.91, 0.71),
                        new HealthThresholdDefinition(71.0, 61.0),
                        new HealthThresholdDefinition(81.0, 76.0)),
                new CoolingConfigDefinition(
                        List.of(new CoolingZoneConfigDefinition("ZONE-01", List.of("C01"), List.of("R01"))),
                        List.of(), List.of(),
                        new CoolingSystemOptionsDefinition(1.2, 1005.0, 19.5, 0.4, 0.1, 55.0, 32.0)),
                DatacenterDataInputMode.POWER_DRIVEN,
                PowerInputGranularity.RACK,
                TemperatureInputGranularity.AISLE,
                new RoomAirTemperatureOptionsDefinition(23.5, 987654.0, 27.5, 345.0),
                new RackCoolingConfigDefinition(1.3, 1006.0, List.of()),
                new ServerAlertPolicy(false)
        );
    }
}

package com.cpz.sim.datacenter.integration;

import com.cpz.sim.datacenter.health.HealthThreshold;
import com.cpz.sim.datacenter.health.ServerAlertReason;
import com.cpz.sim.datacenter.health.ServerHealthOptions;
import com.cpz.sim.datacenter.health.ServerHealthState;
import com.cpz.sim.datacenter.health.ThermalAlertLevel;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.Rack;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.RackLocation;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerConfig;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerRole;
import com.cpz.sim.datacenter.model.ServerThermalProtection;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.model.ThermalRestartPolicy;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import com.cpz.sim.datacenter.snapshot.ServerTemperatureSnapshot;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.system.RackTemperatureInputSystem;
import com.cpz.sim.datacenter.system.ServerHealthSystem;
import com.cpz.sim.datacenter.system.TemperatureInputSystem;
import com.cpz.sim.datacenter.system.TemperatureSystem;
import com.cpz.sim.datacenter.temperature.ServerThermalState;
import com.cpz.sim.datacenter.temperature.SimpleServerTemperatureModel;
import com.cpz.sim.datacenter.temperature.TemperatureSystemOptions;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Identity regression for two distinct physical positions that render the same
 * server code.
 *
 * <p>{@code (A, B-C, D)} and {@code (A-B, C, D)} are different installed
 * positions whose {@link ServerLocation#code()} is {@code A-B-C-D}. Thermal and
 * health state must stay independent for both, and the code-based accessors must
 * reject that shared text instead of picking one of the two candidates.
 *
 * @author CPZ
 */
class ServerCodeCollisionIdentityTest {

    private static final double EPSILON = 0.000001;

    private static final ServerLocation FIRST = new ServerLocation("A", new RackCode("B-C"), "D");
    private static final ServerLocation SECOND = new ServerLocation("A-B", new RackCode("C"), "D");
    private static final ServerLocation UNIQUE = new ServerLocation("Z", new RackCode("R1"), "S1");

    private static final String AMBIGUOUS_CODE = "A-B-C-D";
    private static final String UNIQUE_CODE = "Z-R1-S1";

    private static final TemperatureSystemOptions TEMPERATURE_OPTIONS =
            new TemperatureSystemOptions(25.0, 30.0, 5000.0, 8.0);

    private static final ServerHealthOptions HEALTH_OPTIONS =
            new ServerHealthOptions(new HealthThreshold(0.90, 0.85), new HealthThreshold(80.0, 75.0));

    private static final ServerThermalProtection PROTECTION = new ServerThermalProtection(
            true, 70.0, 60.0, 0.5, 90.0, 50.0, 0.0, ThermalRestartPolicy.AUTOMATIC, 10.0);

    // -------------------------------------------------------------------------
    // Domain premise
    // -------------------------------------------------------------------------

    @Test
    void twoDistinctLocationsRenderTheSameCode() {
        assertAll(
                () -> assertNotEquals(FIRST, SECOND),
                () -> assertEquals(AMBIGUOUS_CODE, FIRST.code()),
                () -> assertEquals(FIRST.code(), SECOND.code()),
                () -> assertNotEquals(FIRST.rackLocation(), SECOND.rackLocation())
        );
    }

    // -------------------------------------------------------------------------
    // 1. Initialization keeps one independent state per physical position
    // -------------------------------------------------------------------------

    @Test
    void initializesOneIndependentStatePerCollidingLocation() {
        Fixture fixture = new Fixture();
        ServerThermalState firstThermal = fixture.temperatures.getThermalStateAt(FIRST);
        ServerThermalState secondThermal = fixture.temperatures.getThermalStateAt(SECOND);
        ServerHealthState firstHealth = fixture.health.getHealthStateAt(FIRST);
        ServerHealthState secondHealth = fixture.health.getHealthStateAt(SECOND);
        firstThermal.setTemperatureCelsius(41.0);
        secondThermal.setTemperatureCelsius(52.0);
        assertAll(
                () -> assertEquals(3, fixture.temperatures.getThermalStatesByLocation().size()),
                () -> assertEquals(3, fixture.health.getHealthStatesByLocation().size()),
                () -> assertNotSame(firstThermal, secondThermal),
                () -> assertNotSame(firstHealth, secondHealth),
                () -> assertEquals(41.0, firstThermal.getTemperatureCelsius(), EPSILON),
                () -> assertEquals(52.0, secondThermal.getTemperatureCelsius(), EPSILON),
                () -> assertTrue(fixture.temperatures.getThermalStatesByLocation().keySet().containsAll(Set.of(FIRST, SECOND))),
                () -> assertTrue(fixture.health.getHealthStatesByLocation().keySet().containsAll(Set.of(FIRST, SECOND)))
        );
    }

    @Test
    void resolvesStatesWithAnEquivalentRebuiltLocation() {
        Fixture fixture = new Fixture();
        ServerLocation rebuiltFirst = new ServerLocation("A", "B-C", "D");
        ServerLocation rebuiltSecond = new ServerLocation("A-B", new RackCode("C"), "D");
        assertAll(
                () -> assertNotSame(FIRST, rebuiltFirst),
                () -> assertSame(fixture.temperatures.getThermalStateAt(FIRST), fixture.temperatures.getThermalStateAt(rebuiltFirst)),
                () -> assertSame(fixture.temperatures.getThermalStateAt(SECOND), fixture.temperatures.getThermalStateAt(rebuiltSecond)),
                () -> assertSame(fixture.health.getHealthStateAt(FIRST), fixture.health.getHealthStateAt(rebuiltFirst)),
                () -> assertSame(fixture.health.getHealthStateAt(SECOND), fixture.health.getHealthStateAt(rebuiltSecond))
        );
    }

    // -------------------------------------------------------------------------
    // 2. Thermal alerts, hysteresis recovery and snapshots resolved by location
    // -------------------------------------------------------------------------

    @Test
    void raisesThermalAlertOnlyForTheOverheatedCollidingServer() {
        Fixture fixture = new Fixture();
        fixture.utilization(0.10);
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 85.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 30.0);

        fixture.health.update(tick(1, 60, 60));

        assertAll(
                () -> assertEquals(HardwareStatus.ALERT, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(Set.of(ServerAlertReason.HIGH_TEMPERATURE), fixture.health.getHealthStateAt(FIRST).getAlertReasons()),
                () -> assertEquals(HardwareStatus.OK, fixture.serverAt(SECOND).getStatus()),
                () -> assertEquals(Set.of(), fixture.health.getHealthStateAt(SECOND).getAlertReasons()),
                () -> assertEquals(ThermalAlertLevel.ELEVATED, fixture.health.getHealthStateAt(FIRST).getThermalAlertLevel()),
                () -> assertEquals(ThermalAlertLevel.NORMAL, fixture.health.getHealthStateAt(SECOND).getThermalAlertLevel())
        );

        Map<ServerLocation, ServerTemperatureSnapshot> temperatureByLocation = fixture.temperatureSnapshot(tick(1, 60, 60));
        Map<ServerLocation, ServerHealthSnapshot> healthByLocation = fixture.healthSnapshot(tick(1, 60, 60));
        assertAll(
                () -> assertEquals(85.0, temperatureByLocation.get(FIRST).temperatureCelsius(), EPSILON),
                () -> assertEquals(30.0, temperatureByLocation.get(SECOND).temperatureCelsius(), EPSILON),
                () -> assertEquals(AMBIGUOUS_CODE, temperatureByLocation.get(FIRST).serverCode()),
                () -> assertEquals(AMBIGUOUS_CODE, temperatureByLocation.get(SECOND).serverCode()),
                () -> assertEquals(HardwareStatus.ALERT, healthByLocation.get(FIRST).status()),
                () -> assertEquals(HardwareStatus.OK, healthByLocation.get(SECOND).status()),
                () -> assertTrue(healthByLocation.get(FIRST).hasAlertReason(ServerAlertReason.HIGH_TEMPERATURE)),
                () -> assertFalse(healthByLocation.get(SECOND).hasAlerts())
        );
    }

    @Test
    void invertsThermalAlertAcrossTheRecoveryThresholds() {
        Fixture fixture = new Fixture();
        fixture.utilization(0.10);
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 85.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 30.0);
        fixture.health.update(tick(1, 60, 60));

        // 78.0 stays inside the hysteresis band of the first server: the alert holds.
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 78.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 82.0);
        fixture.health.update(tick(2, 120, 60));
        assertAll(
                () -> assertEquals(HardwareStatus.ALERT, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(HardwareStatus.ALERT, fixture.serverAt(SECOND).getStatus())
        );

        // 74.0 crosses the clearing threshold of the first server; the second stays hot.
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 74.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 86.0);
        fixture.health.update(tick(3, 180, 60));

        Map<ServerLocation, ServerTemperatureSnapshot> temperatureByLocation = fixture.temperatureSnapshot(tick(3, 180, 60));
        Map<ServerLocation, ServerHealthSnapshot> healthByLocation = fixture.healthSnapshot(tick(3, 180, 60));
        assertAll(
                () -> assertEquals(HardwareStatus.OK, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(Set.of(), fixture.health.getHealthStateAt(FIRST).getAlertReasons()),
                () -> assertEquals(HardwareStatus.ALERT, fixture.serverAt(SECOND).getStatus()),
                () -> assertEquals(Set.of(ServerAlertReason.HIGH_TEMPERATURE), fixture.health.getHealthStateAt(SECOND).getAlertReasons()),
                () -> assertEquals(74.0, temperatureByLocation.get(FIRST).temperatureCelsius(), EPSILON),
                () -> assertEquals(86.0, temperatureByLocation.get(SECOND).temperatureCelsius(), EPSILON),
                () -> assertEquals(ThermalAlertLevel.NORMAL, healthByLocation.get(FIRST).thermalAlertLevel()),
                () -> assertEquals(ThermalAlertLevel.ELEVATED, healthByLocation.get(SECOND).thermalAlertLevel())
        );
    }

    // -------------------------------------------------------------------------
    // 3. Calculated route, temperature-input route and thermal protection
    // -------------------------------------------------------------------------

    @Test
    void calculatedTemperatureRouteKeepsCollidingServersIndependent() {
        Fixture fixture = new Fixture();
        fixture.serverAt(FIRST).setUtilization(0.90);
        fixture.serverAt(SECOND).setUtilization(0.10);
        fixture.datacenter.getServers().forEach(Server::updatePowerConsumption);

        fixture.temperatures.update(tick(1, 60, 60));

        // 460 W and 140 W over a 5000 J/C capacity with a 40 W loss at 30 C.
        assertAll(
                () -> assertEquals(35.04, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(31.20, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON)
        );
    }

    @Test
    void temperatureInputRouteEvaluatesThermalProtectionOnTheCorrectServer() {
        Fixture fixture = new Fixture(protectedConfig());
        TemperatureInputSystem inputSystem = new TemperatureInputSystem(
                fixture.datacenter,
                fixture.temperatures,
                (server, tick) -> FIRST.equals(server.getLocation()) ? 95.0 : 30.0
        );

        inputSystem.update(tick(1, 60, 60));

        assertAll(
                () -> assertEquals(95.0, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(30.0, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(HardwareStatus.OFFLINE, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(ThermalProtectionState.SHUTDOWN, fixture.serverAt(FIRST).getThermalProtectionState()),
                () -> assertEquals(HardwareStatus.OK, fixture.serverAt(SECOND).getStatus()),
                () -> assertEquals(ThermalProtectionState.NORMAL, fixture.serverAt(SECOND).getThermalProtectionState())
        );
    }

    @Test
    void rackTemperatureInputRouteWritesEachCollidingRackIndependently() {
        Fixture fixture = new Fixture();
        RackTemperatureInputSystem inputSystem = new RackTemperatureInputSystem(
                fixture.datacenter,
                fixture.temperatures,
                (rack, tick) -> FIRST.rackLocation().equals(rack) ? 70.0 : 40.0,
                TEMPERATURE_OPTIONS
        );

        inputSystem.update(tick(1, 60, 60));

        assertAll(
                () -> assertEquals(70.0, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(40.0, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON)
        );
    }

    // -------------------------------------------------------------------------
    // 4. Code-based contract: unique, unknown and ambiguous
    // -------------------------------------------------------------------------

    @Test
    void resolvesUniqueCodeAndIgnoresUnknownCodeOnReads() {
        Fixture fixture = new Fixture();
        assertAll(
                () -> assertSame(fixture.temperatures.getThermalStateAt(UNIQUE), fixture.temperatures.getThermalState(UNIQUE_CODE)),
                () -> assertSame(fixture.health.getHealthStateAt(UNIQUE), fixture.health.getHealthState(UNIQUE_CODE)),
                () -> assertNull(fixture.temperatures.getThermalState("UNKNOWN")),
                () -> assertNull(fixture.health.getHealthState("UNKNOWN"))
        );
    }

    @Test
    void writesByUniqueCodeAndRejectsUnknownCode() {
        Fixture fixture = new Fixture();
        fixture.temperatures.setTemperatureCelsius(UNIQUE_CODE, 55.0);
        IllegalArgumentException unknown = assertThrows(
                IllegalArgumentException.class,
                () -> fixture.temperatures.setTemperatureCelsius("UNKNOWN", 55.0)
        );
        assertAll(
                () -> assertEquals(55.0, fixture.temperatures.getThermalStateAt(UNIQUE).getTemperatureCelsius(), EPSILON),
                () -> assertEquals("Unknown server code: UNKNOWN", unknown.getMessage())
        );
    }

    @Test
    void rejectsAmbiguousCodeOnReads() {
        Fixture fixture = new Fixture();
        IllegalArgumentException thermal = assertThrows(
                IllegalArgumentException.class,
                () -> fixture.temperatures.getThermalState(AMBIGUOUS_CODE)
        );
        IllegalArgumentException health = assertThrows(
                IllegalArgumentException.class,
                () -> fixture.health.getHealthState(AMBIGUOUS_CODE)
        );
        assertAll(
                () -> assertTrue(thermal.getMessage().contains(AMBIGUOUS_CODE), thermal.getMessage()),
                () -> assertTrue(thermal.getMessage().contains("ServerLocation"), thermal.getMessage()),
                () -> assertTrue(health.getMessage().contains(AMBIGUOUS_CODE), health.getMessage()),
                () -> assertTrue(health.getMessage().contains("ServerLocation"), health.getMessage())
        );
    }

    @Test
    void rejectedAmbiguousWriteLeavesBothTemperaturesIntact() {
        Fixture fixture = new Fixture();
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 44.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 66.0);

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> fixture.temperatures.setTemperatureCelsius(AMBIGUOUS_CODE, 99.0)
        );

        assertAll(
                () -> assertTrue(exception.getMessage().contains(AMBIGUOUS_CODE), exception.getMessage()),
                () -> assertEquals(44.0, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(66.0, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON)
        );
    }

    @Test
    void preservesNullBlankAndNonFiniteValidations() {
        Fixture fixture = new Fixture();
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.getThermalState(null)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.getThermalState("  ")),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.health.getHealthState(null)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.health.getHealthState("  ")),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.setTemperatureCelsius(null, 30.0)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.setTemperatureCelsius("  ", 30.0)),
                () -> assertEquals("temperatureCelsius must be finite", assertThrows(IllegalArgumentException.class,
                        () -> fixture.temperatures.setTemperatureCelsius(UNIQUE_CODE, Double.NaN)).getMessage()),
                () -> assertEquals("temperatureCelsius must be finite", assertThrows(IllegalArgumentException.class,
                        () -> fixture.temperatures.setTemperatureCelsiusAt(FIRST, Double.POSITIVE_INFINITY)).getMessage()),
                () -> assertThrows(NullPointerException.class, () -> fixture.temperatures.getThermalStateAt(null)),
                () -> assertThrows(NullPointerException.class, () -> fixture.health.getHealthStateAt(null)),
                () -> assertThrows(NullPointerException.class, () -> fixture.temperatures.setTemperatureCelsiusAt(null, 30.0))
        );
    }

    @Test
    void rejectsWritesToAnUnknownLocation() {
        Fixture fixture = new Fixture();
        ServerLocation unknown = new ServerLocation("A", new RackCode("B-C"), "NOT-INSTALLED");
        assertAll(
                () -> assertNull(fixture.temperatures.getThermalStateAt(unknown)),
                () -> assertNull(fixture.health.getHealthStateAt(unknown)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.setTemperatureCelsiusAt(unknown, 30.0))
        );
    }

    // -------------------------------------------------------------------------
    // 5. OFFLINE priority and reset
    // -------------------------------------------------------------------------

    @Test
    void keepsOfflinePriorityPerCollidingLocation() {
        Fixture fixture = new Fixture();
        fixture.utilization(0.95);
        fixture.serverAt(FIRST).setStatus(HardwareStatus.OFFLINE);
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 85.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 85.0);

        fixture.health.update(tick(1, 60, 60));

        assertAll(
                () -> assertEquals(HardwareStatus.OFFLINE, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(Set.of(), fixture.health.getHealthStateAt(FIRST).getAlertReasons()),
                () -> assertEquals(HardwareStatus.ALERT, fixture.serverAt(SECOND).getStatus()),
                () -> assertEquals(
                        Set.of(ServerAlertReason.HIGH_UTILIZATION, ServerAlertReason.HIGH_TEMPERATURE),
                        fixture.health.getHealthStateAt(SECOND).getAlertReasons())
        );
    }

    @Test
    void resetRestoresInitialConditionsAndKeepsCodeResolution() {
        Fixture fixture = new Fixture();
        fixture.utilization(0.95);
        fixture.temperatures.setTemperatureCelsiusAt(FIRST, 88.0);
        fixture.temperatures.setTemperatureCelsiusAt(SECOND, 87.0);
        fixture.health.update(tick(1, 60, 60));

        fixture.temperatures.reset();
        fixture.health.reset();

        assertAll(
                () -> assertEquals(30.0, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(30.0, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(3, fixture.temperatures.getThermalStatesByLocation().size()),
                () -> assertEquals(Set.of(), fixture.health.getHealthStateAt(FIRST).getAlertReasons()),
                () -> assertEquals(Set.of(), fixture.health.getHealthStateAt(SECOND).getAlertReasons()),
                () -> assertEquals(ThermalAlertLevel.NORMAL, fixture.health.getHealthStateAt(FIRST).getThermalAlertLevel()),
                () -> assertEquals(ThermalAlertLevel.NORMAL, fixture.health.getHealthStateAt(SECOND).getThermalAlertLevel()),
                () -> assertEquals(HardwareStatus.OK, fixture.serverAt(FIRST).getStatus()),
                () -> assertEquals(HardwareStatus.OK, fixture.serverAt(SECOND).getStatus()),
                // The rebuilt code index neither goes stale nor starts resolving the collision.
                () -> assertNotNull(fixture.temperatures.getThermalState(UNIQUE_CODE)),
                () -> assertNotNull(fixture.health.getHealthState(UNIQUE_CODE)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.temperatures.getThermalState(AMBIGUOUS_CODE)),
                () -> assertThrows(IllegalArgumentException.class, () -> fixture.health.getHealthState(AMBIGUOUS_CODE))
        );

        fixture.serverAt(FIRST).setUtilization(0.90);
        fixture.serverAt(SECOND).setUtilization(0.10);
        fixture.datacenter.getServers().forEach(Server::updatePowerConsumption);
        fixture.temperatures.update(tick(1, 60, 60));

        assertAll(
                () -> assertEquals(35.04, fixture.temperatures.getThermalStateAt(FIRST).getTemperatureCelsius(), EPSILON),
                () -> assertEquals(31.20, fixture.temperatures.getThermalStateAt(SECOND).getTemperatureCelsius(), EPSILON)
        );
    }

    @Test
    void stillDetectsTrulyDuplicatedPhysicalLocations() {
        ServerConfig config = plainConfig();
        Server server = new Server(FIRST, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
        Server duplicate = new Server(FIRST, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
        assertThrows(
                IllegalArgumentException.class,
                () -> new Datacenter(List.of(rackOf(FIRST)), List.of(server, duplicate))
        );
    }

    // -------------------------------------------------------------------------
    // Fixture
    // -------------------------------------------------------------------------

    private static final class Fixture {

        private final Datacenter datacenter;
        private final TemperatureSystem temperatures;
        private final ServerHealthSystem health;

        private Fixture() {
            this(plainConfig());
        }

        private Fixture(ServerConfig config) {
            this.datacenter = new Datacenter(
                    List.of(rackOf(FIRST), rackOf(SECOND), rackOf(UNIQUE)),
                    List.of(
                            new Server(FIRST, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE),
                            new Server(SECOND, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE),
                            new Server(UNIQUE, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE)
                    )
            );
            this.temperatures = new TemperatureSystem(datacenter, TEMPERATURE_OPTIONS, new SimpleServerTemperatureModel());
            this.health = new ServerHealthSystem(datacenter, temperatures, HEALTH_OPTIONS);
        }

        private Server serverAt(ServerLocation location) {
            return datacenter.getServer(location).orElseThrow();
        }

        private void utilization(double utilization) {
            for (Server server : datacenter.getServers()) {
                server.setUtilization(utilization);
                server.updatePowerConsumption();
            }
        }

        private Map<ServerLocation, ServerTemperatureSnapshot> temperatureSnapshot(SimulationTick tick) {
            return new TemperatureSnapshotProvider(datacenter, temperatures, TEMPERATURE_OPTIONS)
                    .snapshot(tick)
                    .servers()
                    .stream()
                    .collect(Collectors.toMap(ServerTemperatureSnapshot::location, Function.identity()));
        }

        private Map<ServerLocation, ServerHealthSnapshot> healthSnapshot(SimulationTick tick) {
            return new HealthSnapshotProvider(datacenter, health, temperatures)
                    .snapshot(tick)
                    .servers()
                    .stream()
                    .collect(Collectors.toMap(ServerHealthSnapshot::location, Function.identity()));
        }
    }

    private static Rack rackOf(ServerLocation location) {
        RackLocation rackLocation = location.rackLocation();
        return new Rack(rackLocation, "R01", List.of(location.slot()));
    }

    private static ServerConfig plainConfig() {
        return new ServerConfig("model-01", "CPZ", "Collision Server", 100.0f, 500.0f);
    }

    private static ServerConfig protectedConfig() {
        return new ServerConfig("model-02", "CPZ", "Protected Server", 100.0f, 500.0f, null, PROTECTION);
    }

    private static SimulationTick tick(long index, long elapsedSeconds, long deltaSeconds) {
        return new SimulationTick(index, Duration.ofSeconds(elapsedSeconds), Duration.ofSeconds(deltaSeconds));
    }
}

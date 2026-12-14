package com.cpz.sim.datacenter.integration;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.validation.DatacenterConfigValidationException;
import com.cpz.sim.datacenter.factory.DatacenterFactory;
import com.cpz.sim.datacenter.factory.WorkloadFactorProviderFactory;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerConfig;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerRole;
import com.cpz.sim.datacenter.system.WorkloadSystem;
import com.cpz.sim.datacenter.workload.ConstantWorkloadSource;
import com.cpz.sim.datacenter.workload.ScaledWorkloadSource;
import com.cpz.sim.datacenter.workload.ServerWorkloadFactorProvider;
import com.cpz.sim.foundation.time.SimulationTick;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression for per-server workload factors when two installed positions
 * render the same server code.
 *
 * @author CPZ
 */
class WorkloadFactorCollisionIdentityTest {

    private static final ServerLocation FIRST = new ServerLocation("A", new RackCode("B-C"), "D");
    private static final ServerLocation SECOND = new ServerLocation("A-B", new RackCode("C"), "D");

    private static final String MODEL_CODE = "SRV-F03B-001";
    private static final double BASE_UTILIZATION = 0.5;
    private static final double EPSILON = 0.000001;

    @Test
    void twoDistinctLocationsRenderTheSameCode() {
        assertAll(
                () -> assertNotEquals(FIRST, SECOND),
                () -> assertEquals("A-B-C-D", FIRST.code()),
                () -> assertEquals(FIRST.code(), SECOND.code())
        );
    }

    @Test
    void appliesEachWorkloadFactorToItsOwnLocation() {
        DatacenterDefinition definition = definition(
                server(FIRST, 0.5f),
                server(SECOND, 1.5f)
        );
        assertFactorsAndUtilizations(definition, 0.5f, 1.5f, 0.25, 0.75);
    }

    @Test
    void appliesEachWorkloadFactorToItsOwnLocationWithReversedDefinitionOrder() {
        DatacenterDefinition definition = definition(
                server(SECOND, 1.5f),
                server(FIRST, 0.5f)
        );
        assertFactorsAndUtilizations(definition, 0.5f, 1.5f, 0.25, 0.75);
    }

    private static void assertFactorsAndUtilizations(
            DatacenterDefinition definition,
            float expectedFirstFactor,
            float expectedSecondFactor,
            double expectedFirstUtilization,
            double expectedSecondUtilization
    ) {
        Datacenter datacenter = new DatacenterFactory().create(definition);
        ServerWorkloadFactorProvider factors = new WorkloadFactorProviderFactory().create(definition);
        Server first = datacenter.getServer(FIRST).orElseThrow();
        Server second = datacenter.getServer(SECOND).orElseThrow();

        WorkloadSystem workloadSystem = new WorkloadSystem(
                datacenter,
                new ScaledWorkloadSource(new ConstantWorkloadSource(BASE_UTILIZATION), factors)
        );
        workloadSystem.update(tick(1));

        assertAll(
                () -> assertEquals(expectedFirstFactor, factors.getFactor(first), "factor at " + FIRST),
                () -> assertEquals(expectedSecondFactor, factors.getFactor(second), "factor at " + SECOND),
                () -> assertEquals(expectedFirstUtilization, first.getUtilization(), EPSILON, "utilization at " + FIRST),
                () -> assertEquals(expectedSecondUtilization, second.getUtilization(), EPSILON, "utilization at " + SECOND)
        );
    }

    @Test
    void keepsFactorsPerLocationAfterReset() {
        DatacenterDefinition definition = definition(
                server(FIRST, 0.5f),
                server(SECOND, 1.5f)
        );
        Datacenter datacenter = new DatacenterFactory().create(definition);
        ServerWorkloadFactorProvider factors = new WorkloadFactorProviderFactory().create(definition);
        Server first = datacenter.getServer(FIRST).orElseThrow();
        Server second = datacenter.getServer(SECOND).orElseThrow();
        WorkloadSystem workloadSystem = new WorkloadSystem(
                datacenter,
                new ScaledWorkloadSource(new ConstantWorkloadSource(BASE_UTILIZATION), factors)
        );

        workloadSystem.update(tick(1));
        workloadSystem.reset();
        assertAll(
                () -> assertEquals(0.0, first.getUtilization(), EPSILON, "utilization at " + FIRST),
                () -> assertEquals(0.0, second.getUtilization(), EPSILON, "utilization at " + SECOND)
        );

        workloadSystem.update(tick(2));
        assertAll(
                () -> assertEquals(0.25, first.getUtilization(), EPSILON, "utilization at " + FIRST),
                () -> assertEquals(0.75, second.getUtilization(), EPSILON, "utilization at " + SECOND)
        );
    }

    @Test
    void resolvesFactorWithAnEquivalentRebuiltLocation() {
        DatacenterDefinition definition = definition(
                server(FIRST, 0.5f),
                server(SECOND, 1.5f)
        );
        ServerWorkloadFactorProvider factors = new WorkloadFactorProviderFactory().create(definition);
        ServerConfig config = new ServerConfig(MODEL_CODE, "CPZ", "Collision Server", 100.0f, 300.0f);
        Server rebuiltFirst = new Server(
                new ServerLocation("A", "B-C", "D"), config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
        Server rebuiltSecond = new Server(
                new ServerLocation("A-B", new RackCode("C"), "D"), config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
        assertAll(
                () -> assertEquals(0.5f, factors.getFactor(rebuiltFirst)),
                () -> assertEquals(1.5f, factors.getFactor(rebuiltSecond))
        );
    }

    @Test
    void resolvesOmittedColumnFromAnUnambiguousRackCode() {
        // Both rack codes exist in exactly one column, so the column may be omitted
        // and still resolve to two different physical locations.
        DatacenterDefinition definition = definition(
                serverWithoutColumn(FIRST, 0.5f),
                serverWithoutColumn(SECOND, 1.5f)
        );
        assertFactorsAndUtilizations(definition, 0.5f, 1.5f, 0.25, 0.75);
    }

    @Test
    void appliesDefaultFactorWhenTheDefinitionOmitsIt() {
        DatacenterDefinition definition = definition(
                serverWithoutFactor(FIRST),
                server(SECOND, 1.5f)
        );
        assertFactorsAndUtilizations(definition, 1.0f, 1.5f, 0.5, 0.75);
    }

    @Test
    void appliesZeroFactorToItsOwnLocationOnly() {
        DatacenterDefinition definition = definition(
                server(FIRST, 0.0f),
                server(SECOND, 1.5f)
        );
        assertFactorsAndUtilizations(definition, 0.0f, 1.5f, 0.0, 0.75);
    }

    @Test
    void saturatesScaledUtilizationAtOnePerLocation() {
        DatacenterDefinition definition = definition(
                server(FIRST, 3.0f),
                server(SECOND, 1.5f)
        );
        assertFactorsAndUtilizations(definition, 3.0f, 1.5f, 1.0, 0.75);
    }

    @Test
    void rejectsAnInvalidWorkloadFactorBeforeBuildingTheProvider() {
        DatacenterDefinition definition = definition(
                server(FIRST, -1.0f),
                server(SECOND, 1.5f)
        );
        WorkloadFactorProviderFactory factory = new WorkloadFactorProviderFactory();
        DatacenterConfigValidationException exception = assertThrows(
                DatacenterConfigValidationException.class,
                () -> factory.create(definition)
        );
        assertTrue(exception.getMessage().contains("workloadFactor"), exception.getMessage());
    }

    private static ServerDefinition server(ServerLocation location, float workloadFactor) {
        return new ServerDefinition(
                location.column(),
                location.rackCode().value(),
                location.slot(),
                MODEL_CODE,
                "OK",
                ServerRole.GENERAL_PURPOSE,
                workloadFactor
        );
    }

    private static ServerDefinition serverWithoutColumn(ServerLocation location, float workloadFactor) {
        return new ServerDefinition(
                location.rackCode().value(),
                location.slot(),
                MODEL_CODE,
                "OK",
                ServerRole.GENERAL_PURPOSE,
                workloadFactor
        );
    }

    private static ServerDefinition serverWithoutFactor(ServerLocation location) {
        return new ServerDefinition(
                location.column(),
                location.rackCode().value(),
                location.slot(),
                MODEL_CODE,
                "OK",
                ServerRole.GENERAL_PURPOSE
        );
    }

    private static DatacenterDefinition definition(ServerDefinition... servers) {
        return new DatacenterDefinition(
                "F03b Collision Datacenter",
                new DatacenterLayoutDefinition(
                        List.of(
                                rack(FIRST),
                                rack(SECOND)
                        )
                ),
                List.of(new ServerModelDefinition(MODEL_CODE, "CPZ", "Collision Server", 100.0f, 300.0f)),
                List.of(servers),
                null,
                null
        );
    }

    private static RackDefinition rack(ServerLocation location) {
        return new RackDefinition(
                location.rackCode().value(),
                location.column(),
                "R01",
                List.of(location.slot())
        );
    }

    private static SimulationTick tick(long index) {
        return new SimulationTick(index, Duration.ofMinutes(30), Duration.ofMinutes(30));
    }
}

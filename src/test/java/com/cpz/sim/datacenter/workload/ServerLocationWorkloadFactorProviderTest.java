package com.cpz.sim.datacenter.workload;

import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RackCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.model.ServerConfig;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author CPZ
 */
class ServerLocationWorkloadFactorProviderTest {

    private static final ServerLocation FIRST = new ServerLocation("A", new RackCode("B-C"), "D");
    private static final ServerLocation SECOND = new ServerLocation("A-B", new RackCode("C"), "D");
    private static final ServerLocation ABSENT = new ServerLocation("Z", new RackCode("R1"), "S1");

    @Test
    void shouldResolveOneFactorPerCollidingLocation() {
        ServerWorkloadFactorProvider provider =
                new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f, SECOND, 1.5f));
        assertAll(
                () -> assertEquals(0.5f, provider.getFactor(server(FIRST))),
                () -> assertEquals(1.5f, provider.getFactor(server(SECOND)))
        );
    }

    @Test
    void shouldResolveAnEquivalentRebuiltLocation() {
        ServerWorkloadFactorProvider provider =
                new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f, SECOND, 1.5f));
        assertAll(
                () -> assertEquals(0.5f, provider.getFactor(server(new ServerLocation("A", "B-C", "D")))),
                () -> assertEquals(1.5f, provider.getFactor(server(new ServerLocation("A-B", new RackCode("C"), "D"))))
        );
    }

    @Test
    void shouldApplyDefaultFactorOfOneToAnAbsentLocation() {
        ServerWorkloadFactorProvider provider =
                new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f));
        assertEquals(1.0f, provider.getFactor(server(ABSENT)));
    }

    @Test
    void shouldApplyCustomDefaultFactorToAnAbsentLocation() {
        ServerWorkloadFactorProvider provider =
                new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f), 2.5f);
        assertAll(
                () -> assertEquals(2.5f, provider.getFactor(server(ABSENT))),
                () -> assertEquals(0.5f, provider.getFactor(server(FIRST)))
        );
    }

    @Test
    void shouldAcceptZeroFactor() {
        ServerWorkloadFactorProvider provider =
                new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.0f), 0.0f);
        assertAll(
                () -> assertEquals(0.0f, provider.getFactor(server(FIRST))),
                () -> assertEquals(0.0f, provider.getFactor(server(ABSENT)))
        );
    }

    @Test
    void shouldCopyTheFactorMapDefensively() {
        Map<ServerLocation, Float> factors = new HashMap<>();
        factors.put(FIRST, 0.5f);
        ServerWorkloadFactorProvider provider = new ServerLocationWorkloadFactorProvider(factors);
        factors.put(FIRST, 9.0f);
        factors.put(SECOND, 9.0f);
        assertAll(
                () -> assertEquals(0.5f, provider.getFactor(server(FIRST))),
                () -> assertEquals(1.0f, provider.getFactor(server(SECOND)))
        );
    }

    @Test
    void shouldRejectNullArguments() {
        assertAll(
                () -> assertThrows(NullPointerException.class,
                        () -> new ServerLocationWorkloadFactorProvider(null)),
                () -> assertThrows(NullPointerException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f)).getFactor(null))
        );
    }

    @Test
    void shouldRejectNonFiniteOrNegativeFactors() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, Float.NaN))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, Float.POSITIVE_INFINITY))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, -0.5f))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f), Float.NaN)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new ServerLocationWorkloadFactorProvider(Map.of(FIRST, 0.5f), -1.0f))
        );
    }

    private static Server server(ServerLocation location) {
        ServerConfig config = new ServerConfig("SRV-DEMO-001", "CPZ", "Demo Server", 100.0f, 300.0f);
        return new Server(location, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
    }
}

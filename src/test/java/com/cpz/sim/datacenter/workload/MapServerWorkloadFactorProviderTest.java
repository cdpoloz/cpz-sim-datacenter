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
 * Pins the textual contract preserved for existing clients, including its
 * documented limitation with colliding server codes.
 *
 * @author CPZ
 */
class MapServerWorkloadFactorProviderTest {

    private static final ServerLocation FIRST = new ServerLocation("A", new RackCode("B-C"), "D");
    private static final ServerLocation SECOND = new ServerLocation("A-B", new RackCode("C"), "D");
    private static final ServerLocation UNIQUE = new ServerLocation("Z", new RackCode("R1"), "S1");

    @Test
    void shouldResolveFactorByServerCode() {
        ServerWorkloadFactorProvider provider =
                new MapServerWorkloadFactorProvider(Map.of("Z-R1-S1", 0.5f));
        assertEquals(0.5f, provider.getFactor(server(UNIQUE)));
    }

    @Test
    void shouldApplyDefaultFactorOfOneToAnUnknownCode() {
        ServerWorkloadFactorProvider provider =
                new MapServerWorkloadFactorProvider(Map.of("OTHER", 0.5f));
        assertEquals(1.0f, provider.getFactor(server(UNIQUE)));
    }

    @Test
    void shouldApplyCustomDefaultFactor() {
        ServerWorkloadFactorProvider provider =
                new MapServerWorkloadFactorProvider(Map.of("OTHER", 0.5f), 2.5f);
        assertEquals(2.5f, provider.getFactor(server(UNIQUE)));
    }

    @Test
    void shouldCopyTheFactorMapDefensively() {
        Map<String, Float> factors = new HashMap<>();
        factors.put("Z-R1-S1", 0.5f);
        ServerWorkloadFactorProvider provider = new MapServerWorkloadFactorProvider(factors);
        factors.put("Z-R1-S1", 9.0f);
        assertEquals(0.5f, provider.getFactor(server(UNIQUE)));
    }

    @Test
    void shouldRejectBlankCodesAndInvalidFactors() {
        assertAll(
                () -> assertThrows(NullPointerException.class,
                        () -> new MapServerWorkloadFactorProvider(null)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new MapServerWorkloadFactorProvider(Map.of("  ", 0.5f))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new MapServerWorkloadFactorProvider(Map.of("Z-R1-S1", Float.NaN))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new MapServerWorkloadFactorProvider(Map.of("Z-R1-S1", -0.5f))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new MapServerWorkloadFactorProvider(Map.of("Z-R1-S1", 0.5f), -1.0f)),
                () -> assertThrows(NullPointerException.class,
                        () -> new MapServerWorkloadFactorProvider(Map.of("Z-R1-S1", 0.5f)).getFactor(null))
        );
    }

    /**
     * Documented limitation: a textual map cannot separate two installed
     * positions that render the same code, so both read the single stored value.
     * The configuration path avoids this by using
     * {@link ServerLocationWorkloadFactorProvider}.
     */
    @Test
    void shouldShareOneFactorBetweenCollidingServerCodes() {
        ServerWorkloadFactorProvider provider =
                new MapServerWorkloadFactorProvider(Map.of("A-B-C-D", 1.5f));
        assertAll(
                () -> assertEquals(FIRST.code(), SECOND.code()),
                () -> assertEquals(1.5f, provider.getFactor(server(FIRST))),
                () -> assertEquals(1.5f, provider.getFactor(server(SECOND)))
        );
    }

    private static Server server(ServerLocation location) {
        ServerConfig config = new ServerConfig("SRV-DEMO-001", "CPZ", "Demo Server", 100.0f, 300.0f);
        return new Server(location, config, HardwareStatus.OK, ServerRole.GENERAL_PURPOSE);
    }
}

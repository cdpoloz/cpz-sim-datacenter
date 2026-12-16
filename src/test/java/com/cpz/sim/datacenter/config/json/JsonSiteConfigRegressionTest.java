package com.cpz.sim.datacenter.config.json;

import com.cpz.sim.datacenter.config.DatacenterConfigException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regression guard: a single-room consumer must never run part of a site.
 *
 * @author CPZ
 */
class JsonSiteConfigRegressionTest {

    @TempDir
    Path tempDirectory;

    private Path writeHybrid() throws IOException {
        String json = """
                {
                  "name": "Hybrid Datacenter",
                  "rooms": [
                    { "name": "Room B", "layout": { "room": { "code": "ROOM-B", "name": "B" }, "racks": [] },
                      "serverModels": [], "servers": [] }
                  ],
                  "layout": {
                    "room": { "code": "ROOM-A", "name": "A" },
                    "racks": [ { "code": "R01", "column": "C01", "row": "R01", "slots": ["S01"] } ]
                  },
                  "serverModels": [
                    { "modelCode": "MODEL-01", "manufacturer": "CPZ", "model": "Demo",
                      "idlePowerWatts": 100.0, "maxPowerWatts": 300.0 }
                  ],
                  "servers": [
                    { "column": "C01", "rackCode": "R01", "slot": "S01", "modelCode": "MODEL-01",
                      "status": "OK", "workloadFactor": 1.0 }
                  ]
                }
                """;
        return Files.writeString(tempDirectory.resolve("hybrid.json"), json);
    }

    @Test
    void shouldRejectRoomsBesideATraditionalDefinition() throws IOException {
        Path path = writeHybrid();
        assertThrows(DatacenterConfigException.class, () -> new JsonDatacenterConfigLoader().load(path));
    }
}

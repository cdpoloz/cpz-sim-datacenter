package com.cpz.sim.datacenter.dataset;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.example.SyntheticDatasetGenerator;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.ServerLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterizes two properties of the admitted single-room replay that the rest of MS08 depends on
 * and that no other test pins down: an installed {@code OFFLINE} server is still required to have a
 * series and still keeps its observation, while its simulated consumption is omitted; and a recorded
 * utilization reaches the model unscaled, whatever workload factor the installation declares.
 *
 * <p>The workbook is generated into a temporary directory from the project's own template, so this
 * test depends on no external dataset.
 *
 * @author CPZ
 */
class DatasetReplayObservedInputCharacterizationTest {

    @TempDir
    static Path temporary;

    private static final Path CONFIGURATION_PATH = Path.of("data/config/synthetic-dataset-pilot.json");
    private static final Path TEMPLATE =
            Path.of("docs/templates/datacenter-customer-dataset-template.xlsx");
    private static final Duration STEP = Duration.ofMinutes(15);

    /** The first installed location, which this test takes offline. */
    private static final ServerLocation OFFLINE_LOCATION = new ServerLocation("C01", "SYN-R01", "U01");

    private static DatacenterDefinition pilot;
    private static CustomerDataset dataset;

    @BeforeAll
    static void load() throws Exception {
        Path workbook = temporary.resolve("characterization.xlsx");
        SyntheticDatasetGenerator.generate(TEMPLATE, workbook);
        pilot = new JsonDatacenterConfigLoader().load(CONFIGURATION_PATH);
        dataset = new XlsxCustomerDatasetLoader().load(workbook);
    }

    /**
     * Returns the pilot installation with its first server offline and every server carrying a
     * workload factor a scaled synthetic source would multiply by.
     */
    private static DatacenterDefinition installation() {
        List<ServerDefinition> servers = new ArrayList<>();
        for (ServerDefinition server : pilot.servers()) {
            boolean offline = OFFLINE_LOCATION.column().equals(server.column())
                    && OFFLINE_LOCATION.rackCode().value().equals(server.rackCode())
                    && OFFLINE_LOCATION.slot().equals(server.slot());
            servers.add(new ServerDefinition(server.column(), server.rackCode(), server.slot(),
                    server.modelCode(), offline ? HardwareStatus.OFFLINE.name() : server.status(),
                    server.role(), 2.0f));
        }
        return new DatacenterDefinition(pilot.name(), pilot.layout(), pilot.serverModels(), servers,
                pilot.temperature());
    }

    private static DatasetReplaySession session(DatacenterDataInputMode mode, CustomerDataset observations) {
        return DatasetReplaySession.prepare(installation(), observations, "synthetic-dataset-pilot", "1",
                new DatasetReplayPlan(mode, SyntheticDatasetGenerator.START, 2, STEP, STEP));
    }

    @ParameterizedTest
    @EnumSource(value = DatacenterDataInputMode.class, names = {"UTILIZATION_DRIVEN", "POWER_DRIVEN"})
    void offlineServerKeepsItsObservationAndConsumesNothing(DatacenterDataInputMode mode) {
        DatasetReplayFrame frame = session(mode, dataset).advance().orElseThrow();

        DatasetReplayFrame.ServerResult offline = frame.servers().stream()
                .filter(result -> result.location().equals(OFFLINE_LOCATION))
                .findFirst().orElseThrow();
        // The observation is read and handed back unchanged, which is what distinguishes
        // "not consumed" from "absent".
        assertNotEquals(0.0, offline.original().number("utilizationFraction"));
        assertNotEquals(0.0, offline.original().number("electricalPowerWatts"));
        // The simulated result is zero in both modes: an observation cannot power an offline server.
        assertEquals(0.0, offline.resultUtilizationFraction());
        assertEquals(0.0, offline.resultPowerWatts());

        // Every other installed server did consume its own observation.
        assertTrue(frame.servers().stream()
                .filter(result -> !result.location().equals(OFFLINE_LOCATION))
                .allMatch(result -> result.resultPowerWatts() > 0.0));
    }

    @Test
    void offlineServerIsStillRequiredToHaveASeries() {
        List<DatasetRow> kept = new ArrayList<>();
        for (DatasetRow row : dataset.rows("ServerSamples"))
            if (!OFFLINE_LOCATION.equals(new ServerLocation(row.text("column"), row.text("rackCode"),
                    row.text("slot")))) kept.add(row);
        assertNotEquals(dataset.rows("ServerSamples").size(), kept.size());

        LinkedHashMap<String, List<DatasetRow>> sheets = new LinkedHashMap<>(dataset.sheets());
        sheets.put("ServerSamples", kept);
        CustomerDataset withoutOfflineSeries = new CustomerDataset(dataset.metadata(), sheets);

        DatasetReplayException failure = assertThrows(DatasetReplayException.class,
                () -> session(DatacenterDataInputMode.UTILIZATION_DRIVEN, withoutOfflineSeries));
        assertEquals(DatasetReplayException.Kind.DATASET_CONTENT, failure.kind());
        assertTrue(failure.getMessage().contains("No dataset series for installed server"),
                failure.getMessage());
    }

    @Test
    void recordedUtilizationIsAppliedWithoutTheInstalledWorkloadFactor() {
        DatasetReplayFrame frame = session(DatacenterDataInputMode.UTILIZATION_DRIVEN, dataset)
                .advance().orElseThrow();
        for (DatasetReplayFrame.ServerResult result : frame.servers()) {
            if (result.location().equals(OFFLINE_LOCATION)) continue;
            // The installation declares a factor of 2.0; the recorded fraction reaches the model as it
            // was recorded, so no synthetic scaling is applied to an observation.
            assertEquals(result.original().number("utilizationFraction"),
                    result.resultUtilizationFraction(), 1e-9,
                    () -> "scaled observation at " + result.location().code());
        }
    }
}

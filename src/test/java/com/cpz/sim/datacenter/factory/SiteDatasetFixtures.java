package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.DatasetRow;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerRole;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Small two-room datasets built in memory, reproducing the shape of the external MS08 workbooks.
 *
 * <p>The same generating rule as the distributed fixtures: for the server of index {@code j} and
 * the sample of index {@code m}, the recorded fraction is {@code (base + j % 14 + 3m) / 100} and
 * the recorded power is {@code idle + (max - idle) * (fraction + 0.05)}, rounded to hundredths.
 * The deliberate gap of {@code 0.05} between the two is what makes it visible when a simulated
 * estimate has been substituted for an observation.
 *
 * <p>Nothing here reads a file. Every scenario is a value, so a test can produce dozens of variants
 * without touching a disk, and no permanent test depends on a dataset shipped outside the project.
 *
 * @author CPZ
 */
final class SiteDatasetFixtures {

    /** The common start of the fixtures, and the first point of their grids. */
    static final Instant START = Instant.parse("2026-12-01T00:00:00Z");

    private SiteDatasetFixtures() {
        throw new AssertionError("SiteDatasetFixtures is a static helper and is not instantiable");
    }

    /**
     * One room of a scenario.
     *
     * @param roomCode its code, used exactly as written
     * @param datasetId the identity its workbook declares and its run expects
     * @param slots how many slots its single rack has, one installed server each
     * @param base the fraction base, {@code 20} in the first room and {@code 55} in the second
     * @param offsetSeconds the seconds after the coverage start at which it was sampled
     * @param idleWatts the idle rating of its server model
     * @param maxWatts the maximum rating of its server model
     * @param hold how long one of its observations stays usable, exclusive
     * @param offlineSlots the slots installed {@code OFFLINE}
     */
    record RoomSpec(
            String roomCode,
            String datasetId,
            int slots,
            double base,
            List<Integer> offsetSeconds,
            float idleWatts,
            float maxWatts,
            Duration hold,
            Set<String> offlineSlots
    ) {

        RoomSpec {
            offsetSeconds = List.copyOf(offsetSeconds);
            offlineSlots = Set.copyOf(offlineSlots);
        }

        RoomSpec(String roomCode, String datasetId, int slots, double base,
                List<Integer> offsetSeconds, float idleWatts, float maxWatts, Duration hold) {
            this(roomCode, datasetId, slots, base, offsetSeconds, idleWatts, maxWatts, hold, Set.of());
        }

        RoomCode code() {
            return new RoomCode(roomCode);
        }

        Path workbook() {
            return Path.of(roomCode + ".xlsx");
        }

        String slot(int index) {
            return String.format(Locale.ROOT, "S%02d", index + 1);
        }
    }

    /** The first room of the external fixtures: four samples three seconds apart, holding three. */
    static RoomSpec firstRoom(int slots) {
        return new RoomSpec("ROOM-01", "MS08-ROOM-01", slots, 20, List.of(0, 3, 6, 9),
                100.0f, 300.0f, Duration.ofSeconds(3));
    }

    /** The second room: six samples two seconds apart, holding two. */
    static RoomSpec secondRoom(int slots) {
        return new RoomSpec("ROOM-02", "MS08-ROOM-02", slots, 55, List.of(0, 2, 4, 6, 8, 10),
                220.0f, 600.0f, Duration.ofSeconds(2));
    }

    /** The recorded fraction of one server at one sample, as the external fixtures generate it. */
    static double utilization(double base, int serverIndex, int sampleIndex) {
        return (base + serverIndex % 14 + 3.0 * sampleIndex) / 100.0;
    }

    /** The recorded power of one observation, deliberately above the linear model. */
    static double watts(float idleWatts, float maxWatts, double utilization) {
        return Math.round((idleWatts + (maxWatts - idleWatts) * (utilization + 0.05)) * 100.0) / 100.0;
    }

    /** The declaration of one room: one rack, one server per slot, no cooling and no health. */
    static DatacenterDefinition definition(RoomSpec spec) {
        List<String> slots = new ArrayList<>();
        List<ServerDefinition> servers = new ArrayList<>();
        for (int index = 0; index < spec.slots(); index++) {
            String slot = spec.slot(index);
            slots.add(slot);
            servers.add(new ServerDefinition("C01", "R01", slot, "MODEL",
                    spec.offlineSlots().contains(slot) ? HardwareStatus.OFFLINE.name() : "OK",
                    ServerRole.GENERAL_PURPOSE, 1.0f));
        }
        return new DatacenterDefinition("Room " + spec.roomCode(),
                new DatacenterLayoutDefinition(
                        new RoomDefinition(spec.roomCode(), "Name " + spec.roomCode()),
                        List.of(new RackDefinition("R01", "C01", "R01", slots))),
                List.of(new ServerModelDefinition("MODEL", "CPZ", "Model",
                        spec.idleWatts(), spec.maxWatts())),
                servers, null);
    }

    static Datacenter model(RoomSpec spec) {
        return new DatacenterFactory().create(definition(spec));
    }

    static DatacenterSiteDefinition site(RoomSpec... rooms) {
        List<RoomScopedDatacenterDefinition> scoped = new ArrayList<>();
        for (RoomSpec spec : rooms) scoped.add(new RoomScopedDatacenterDefinition(definition(spec)));
        return new DatacenterSiteDefinition("Site", scoped);
    }

    /** The metadata of one room's workbook, with the coverage the scenario declares. */
    static Map<String, Object> metadata(RoomSpec spec, Instant coverageStart,
            Instant coverageEndExclusive) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("schemaVersion", "0.1-proposed");
        values.put("datasetId", spec.datasetId());
        values.put("partId", "P01");
        values.put("configurationId", "CPZ-MS08");
        values.put("configurationVersion", "v1");
        values.put("roomCode", spec.roomCode());
        values.put("sourceName", "SiteDatasetFixtures");
        values.put("sourceTimezone", "UTC");
        values.put("normalizedAtUtc", coverageStart.toString());
        values.put("nominalSamplingIntervalSeconds",
                (double) Math.max(1, spec.offsetSeconds().size() < 2 ? 1
                        : spec.offsetSeconds().get(1) - spec.offsetSeconds().getFirst()));
        values.put("coverageStartUtc", coverageStart.toString());
        values.put("coverageEndExclusiveUtc", coverageEndExclusive.toString());
        values.put("sourceManifest", "generated by the tests; never customer data");
        values.put("normalizationNotes", "Synthetic server inputs only.");
        return values;
    }

    /** One room's observations, sampled at the declared offsets after {@code coverageStart}. */
    static CustomerDataset dataset(RoomSpec spec, Instant coverageStart,
            Instant coverageEndExclusive) {
        return dataset(spec, coverageStart, coverageEndExclusive, rows -> { });
    }

    /**
     * One room's observations, with a chance to edit the raw rows before they are frozen.
     *
     * @param spec the room
     * @param coverageStart the instant its offsets are measured from and its coverage opens at
     * @param coverageEndExclusive the instant its coverage closes before
     * @param edit applied to the mutable rows, in generation order
     * @return the observations
     */
    static CustomerDataset dataset(RoomSpec spec, Instant coverageStart,
            Instant coverageEndExclusive, Consumer<List<Map<String, Object>>> edit) {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (int server = 0; server < spec.slots(); server++)
            for (int sample = 0; sample < spec.offsetSeconds().size(); sample++) {
                double utilization = utilization(spec.base(), server, sample);
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("timestampUtc",
                        coverageStart.plusSeconds(spec.offsetSeconds().get(sample)).toString());
                values.put("roomCode", spec.roomCode());
                values.put("column", "C01");
                values.put("rackCode", "R01");
                values.put("slot", spec.slot(server));
                values.put("utilizationFraction", utilization);
                values.put("electricalPowerWatts",
                        watts(spec.idleWatts(), spec.maxWatts(), utilization));
                values.put("sampleKind", "INSTANTANEOUS");
                values.put("quality", "VALID");
                values.put("provenance", "ASSUMED");
                raw.add(values);
            }
        edit.accept(raw);
        List<DatasetRow> rows = new ArrayList<>();
        for (int index = 0; index < raw.size(); index++)
            rows.add(new DatasetRow("ServerSamples", index + 7, raw.get(index)));
        Map<String, List<DatasetRow>> sheets = new LinkedHashMap<>();
        sheets.put("EntityMapping", List.of());
        sheets.put("ServerSamples", rows);
        sheets.put("RackSamples", List.of());
        sheets.put("RoomSamples", List.of());
        sheets.put("CoolingSamples", List.of());
        return new CustomerDataset(metadata(spec, coverageStart, coverageEndExclusive), sheets);
    }

    /** The shared composition-ready room of the test resources: cooling, rack cooling, room air. */
    private static final Path COMPOSITION =
            Path.of("src/test/resources/datacenter/composition-datacenter.json");

    /**
     * A composition-ready room, re-coded and re-moded, which a {@link RoomSimulationSession} accepts.
     *
     * <p>The thermal blocks a coupled room needs are kept for the two electrical modes and dropped
     * for {@code TEMPERATURE_DRIVEN}, which observes its own telemetry instead.
     *
     * @param roomCode the code this copy declares
     * @param mode its declared input mode
     * @param power its power granularity
     * @param temperature its temperature granularity
     * @return the declaration
     */
    static DatacenterDefinition compositionRoom(String roomCode, DatacenterDataInputMode mode,
            PowerInputGranularity power, TemperatureInputGranularity temperature) {
        DatacenterDefinition base = new JsonDatacenterConfigLoader().load(COMPOSITION);
        boolean coupled = mode != DatacenterDataInputMode.TEMPERATURE_DRIVEN;
        return new DatacenterDefinition(base.name(),
                new DatacenterLayoutDefinition(new RoomDefinition(roomCode, "Room " + roomCode),
                        base.layout().hotAisles(), base.layout().racks()),
                base.serverModels(), base.servers(), base.temperature(), base.health(),
                base.cooling(), mode, power, temperature,
                coupled ? base.roomAirTemperature() : null,
                coupled ? base.rackCooling() : null,
                base.alertPolicy());
    }

    /** The same room with the electrical defaults of the shared configuration. */
    static DatacenterDefinition compositionRoom(String roomCode, DatacenterDataInputMode mode) {
        return compositionRoom(roomCode, mode, PowerInputGranularity.SERVER,
                TemperatureInputGranularity.RACK);
    }

    /**
     * Observations for every server a definition installs, by the rule the fixtures generate with.
     *
     * <p>Servers are taken in declaration order, so the index {@code j} of the rule is the position
     * of the server in {@code definition.servers()}, and the ratings are those of its own model.
     *
     * @param definition the room to generate for
     * @param datasetId the identity the workbook declares
     * @param base the fraction base of this room
     * @param offsetSeconds the seconds after {@code coverageStart} at which it was sampled
     * @param coverageStart the instant the offsets are measured from
     * @param coverageEndExclusive the instant its coverage closes before
     * @param edit applied to the mutable rows, in generation order
     * @return the observations
     */
    static CustomerDataset datasetFor(DatacenterDefinition definition, String datasetId, double base,
            List<Integer> offsetSeconds, Instant coverageStart, Instant coverageEndExclusive,
            Consumer<List<Map<String, Object>>> edit) {
        String roomCode = definition.layout().room().code();
        Map<String, ServerModelDefinition> models = new LinkedHashMap<>();
        for (ServerModelDefinition model : definition.serverModels())
            models.put(model.modelCode(), model);
        List<Map<String, Object>> raw = new ArrayList<>();
        List<ServerDefinition> servers = definition.servers();
        for (int index = 0; index < servers.size(); index++) {
            ServerDefinition server = servers.get(index);
            ServerModelDefinition model = models.get(server.modelCode());
            for (int sample = 0; sample < offsetSeconds.size(); sample++) {
                double utilization = utilization(base, index, sample);
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("timestampUtc",
                        coverageStart.plusSeconds(offsetSeconds.get(sample)).toString());
                values.put("roomCode", roomCode);
                values.put("column", server.column());
                values.put("rackCode", server.rackCode());
                values.put("slot", server.slot());
                values.put("utilizationFraction", utilization);
                values.put("electricalPowerWatts",
                        watts(model.idlePowerWatts(), model.maxPowerWatts(), utilization));
                values.put("sampleKind", "INSTANTANEOUS");
                values.put("quality", "VALID");
                values.put("provenance", "ASSUMED");
                raw.add(values);
            }
        }
        edit.accept(raw);
        List<DatasetRow> rows = new ArrayList<>();
        for (int index = 0; index < raw.size(); index++)
            rows.add(new DatasetRow("ServerSamples", index + 7, raw.get(index)));
        Map<String, List<DatasetRow>> sheets = new LinkedHashMap<>();
        sheets.put("EntityMapping", List.of());
        sheets.put("ServerSamples", rows);
        sheets.put("RackSamples", List.of());
        sheets.put("RoomSamples", List.of());
        sheets.put("CoolingSamples", List.of());
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("schemaVersion", "0.1-proposed");
        metadata.put("datasetId", datasetId);
        metadata.put("partId", "P01");
        metadata.put("configurationId", "CPZ-MS08");
        metadata.put("configurationVersion", "v1");
        metadata.put("roomCode", roomCode);
        metadata.put("sourceName", "SiteDatasetFixtures");
        metadata.put("sourceTimezone", "UTC");
        metadata.put("normalizedAtUtc", coverageStart.toString());
        metadata.put("nominalSamplingIntervalSeconds", offsetSeconds.size() < 2 ? 1.0
                : (double) (offsetSeconds.get(1) - offsetSeconds.getFirst()));
        metadata.put("coverageStartUtc", coverageStart.toString());
        metadata.put("coverageEndExclusiveUtc", coverageEndExclusive.toString());
        metadata.put("sourceManifest", "generated by the tests; never customer data");
        metadata.put("normalizationNotes", "Synthetic server inputs only.");
        return new CustomerDataset(metadata, sheets);
    }

    /**
     * Imports observations of any definition through the production importer.
     *
     * @throws IllegalStateException if they are not importable, naming the diagnostics
     */
    static RoomDatasetImport importedFor(DatacenterDefinition definition, CustomerDataset dataset,
            ReplayRoomSource source) {
        RoomCode room = new RoomCode(definition.layout().room().code());
        SiteDatasetImporter.RoomAttempt attempt = new SiteDatasetImporter().examine(room, source,
                definition, new DatacenterFactory().create(definition), dataset, "0".repeat(64));
        return attempt.imported().orElseThrow(() -> new IllegalStateException(
                "the fixture is not importable: " + attempt.diagnostics()));
    }

    /** A replay entry naming the workbook of a room, with the identity the fixtures declare. */
    static ReplayRoomSource replayOf(String roomCode, String datasetId,
            DatacenterDataInputMode mode, Duration hold) {
        return new ReplayRoomSource(mode, Path.of(roomCode + ".xlsx"),
                new RoomDatasetBinding(datasetId, "CPZ-MS08", "v1", "P01"), hold);
    }

    /** The blank normalised workbook the project ships. */
    private static final Path TEMPLATE =
            Path.of("docs/templates/datacenter-customer-dataset-template.xlsx");

    /**
     * Writes observations into a real {@code 0.1-proposed} workbook, so a test can exercise the
     * whole import, digest and close path on an actual file.
     *
     * <p>The project's own blank template is filled in and written somewhere else; the template is
     * only ever read. The metadata rows the template already declares are filled by name, and the
     * observation sheets are emptied and rewritten by header name, so a reordered template still
     * produces a correct file.
     *
     * @param dataset the observations to write
     * @param output where to write them; must not exist
     * @return {@code output}
     *
     * @throws IOException if the template cannot be read or the output written
     */
    static Path writeWorkbook(CustomerDataset dataset, Path output) throws IOException {
        try (InputStream input = Files.newInputStream(TEMPLATE);
             Workbook workbook = new XSSFWorkbook(input)) {
            Sheet metadata = workbook.getSheet("Dataset");
            for (int index = 6; index <= metadata.getLastRowNum(); index++) {
                Row row = metadata.getRow(index);
                if (row == null || row.getCell(0) == null) continue;
                Object value = dataset.metadata().get(row.getCell(0).getStringCellValue());
                if (value != null) set(row.createCell(1), value);
            }
            for (String name : List.of("EntityMapping", "ServerSamples", "RackSamples",
                    "RoomSamples", "CoolingSamples")) {
                Sheet sheet = workbook.getSheet(name);
                for (int index = sheet.getLastRowNum(); index >= 6; index--) {
                    Row row = sheet.getRow(index);
                    if (row != null) sheet.removeRow(row);
                }
                for (DatasetRow source : dataset.rows(name)) {
                    Row row = sheet.createRow(Math.max(6, sheet.getLastRowNum() + 1));
                    for (Cell header : sheet.getRow(5)) {
                        Object value = source.values().get(header.getStringCellValue());
                        if (value != null) set(row.createCell(header.getColumnIndex()), value);
                    }
                }
            }
            Files.createDirectories(output.toAbsolutePath().getParent());
            try (OutputStream stream = Files.newOutputStream(output)) {
                workbook.write(stream);
            }
        }
        return output;
    }

    private static void set(Cell cell, Object value) {
        switch (value) {
            case Number number -> cell.setCellValue(number.doubleValue());
            case Boolean flag -> cell.setCellValue(flag);
            default -> cell.setCellValue(value.toString());
        }
    }

    static RoomDatasetBinding binding(RoomSpec spec) {
        return new RoomDatasetBinding(spec.datasetId(), "CPZ-MS08", "v1", "P01");
    }

    static ReplayRoomSource replay(RoomSpec spec, DatacenterDataInputMode mode) {
        return new ReplayRoomSource(mode, spec.workbook(), binding(spec), spec.hold());
    }

    /**
     * Imports one room's observations through the production importer.
     *
     * @throws IllegalStateException if the observations are not importable, naming the diagnostics
     */
    static RoomDatasetImport imported(RoomSpec spec, CustomerDataset dataset,
            DatacenterDataInputMode mode) {
        SiteDatasetImporter.RoomAttempt attempt = new SiteDatasetImporter().examine(spec.code(),
                replay(spec, mode), definition(spec), model(spec), dataset, "0".repeat(64));
        return attempt.imported().orElseThrow(() -> new IllegalStateException(
                "the fixture is not importable: " + attempt.diagnostics()));
    }

    /** The import of a whole run, in the order the rooms are given. */
    static SiteDatasetImport site(SiteDatasetPlan plan, RoomDatasetImport... rooms) {
        Map<RoomCode, RoomDatasetImport> byRoom = new LinkedHashMap<>();
        for (RoomDatasetImport room : rooms) byRoom.put(room.room(), room);
        return new SiteDatasetImport(plan, byRoom);
    }

    /** A plan that replays every given room over a common grid. */
    static SiteDatasetPlan plan(Instant start, int points, Duration step,
            DatacenterDataInputMode mode, RoomSpec... rooms) {
        List<SiteDatasetPlan.RoomEntry> entries = new ArrayList<>();
        for (RoomSpec spec : rooms)
            entries.add(new SiteDatasetPlan.RoomEntry(spec.code(), replay(spec, mode)));
        return SiteDatasetPlan.of(start, points, step, entries);
    }
}

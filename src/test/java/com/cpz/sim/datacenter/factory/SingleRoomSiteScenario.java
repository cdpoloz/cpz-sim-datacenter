package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.RoomDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.cpz.sim.datacenter.model.RoomCode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * One admitted shape of a <b>single-room site</b>, written to disk as the two files MS05g compares.
 *
 * <p>Every scenario is a deterministic variant of
 * {@code src/test/resources/datacenter/composition-datacenter.json}, the same small checked-in room
 * the MS05 suites already use: only the input mode, the two telemetry granularities, the optional
 * coupled room-air block and the declared room identity change. Nothing else is touched, so a
 * difference between two runs of one scenario can only come from the path that produced it.
 *
 * <h2>One body, two readers</h2>
 * <p>A scenario writes the room body <b>once</b> and hands it to both sides. In the default shape it
 * writes a single traditional file, read by {@link com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader#load}
 * for the reference and by {@code loadSite} for the site, so the two sides cannot disagree on their
 * configuration even in principle. A {@linkplain #siteFormat() site-format} scenario additionally
 * writes a {@code rooms} file holding the very same node, which is how a site that declares its own
 * room code — one that is not the {@code ROOM-01} fallback — is covered.
 *
 * <h2>Room identity</h2>
 * <p>{@link #declaredRoomCode()} is what the file declares, and {@code null} means the file declares
 * no {@code layout.room} at all: that is the only shape where the {@code ROOM-01} fallback of
 * {@link com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition#fromSingleRoom} may act.
 * Such a definition cannot be scoped to a room as it stands, so
 * {@link #withRoomIdentity(DatacenterDefinition, String, String)} adds that one metadata — and
 * {@link #withoutRoomIdentity(DatacenterDefinition)} takes it away again, which is how a test proves
 * the normalisation changed nothing else.
 *
 * @author CPZ
 */
record SingleRoomSiteScenario(
        String id,
        DatacenterDataInputMode mode,
        PowerInputGranularity powerGranularity,
        TemperatureInputGranularity temperatureGranularity,
        boolean coupledRoom,
        Duration step,
        String declaredRoomCode,
        boolean siteFormat
) {

    /** The only code {@code fromSingleRoom} may invent, and only for a room that declares none. */
    static final String FALLBACK_ROOM_CODE = "ROOM-01";

    /** A declared code that is deliberately not the fallback, so the two cannot be confused. */
    static final String DISTINCT_ROOM_CODE = "ROOM-ALPHA";

    /** Name given to the wrapping site of a site-format scenario. */
    static final String SITE_NAME = "MS05g single-room site";

    /** Base configuration every scenario derives from, shared with {@link CompositionScenario}. */
    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");

    SingleRoomSiteScenario {
        Objects.requireNonNull(id, "id cannot be null");
        Objects.requireNonNull(mode, "mode cannot be null");
        Objects.requireNonNull(powerGranularity, "powerGranularity cannot be null");
        Objects.requireNonNull(temperatureGranularity, "temperatureGranularity cannot be null");
        Objects.requireNonNull(step, "step cannot be null");
        if (siteFormat && declaredRoomCode == null)
            throw new IllegalArgumentException("a site-format scenario must declare its room code: " + id);
    }

    /**
     * Returns the scenarios MS05g covers, with no invalid combination forced.
     *
     * <p>The first six reproduce the matrix of {@link RoomSessionCaptureEquivalenceTest} exactly, so
     * what that suite proves about a session is re-proved here about a published site. The next two
     * complete the admitted granularities: {@code POWER_DRIVEN} at {@code RACK}, and
     * {@code TEMPERATURE_DRIVEN} at {@code AISLE}. The last two cover the two identities a
     * single-room site can have: one declared and different from the fallback, read from a real
     * {@code rooms} file, and one absent, where the fallback is the only thing that can supply it.
     *
     * <p>{@code TEMPERATURE_DRIVEN} never appears coupled: {@code DatacenterConfigValidator} rejects
     * {@code rackCooling} for that mode, and the coupled block is what brings dedicated rack cooling.
     */
    static List<SingleRoomSiteScenario> matrix() {
        return List.of(
                traditional("utilization-coupled", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, true,
                        Duration.ofMinutes(1)),
                traditional("utilization-legacy", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, false,
                        Duration.ofMinutes(1)),
                traditional("utilization-coupled-1500ms", DatacenterDataInputMode.UTILIZATION_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, true,
                        Duration.ofMillis(1_500)),
                traditional("power-coupled", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, true,
                        Duration.ofMinutes(1)),
                traditional("power-legacy-1500ms", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, false,
                        Duration.ofMillis(1_500)),
                traditional("temperature-legacy", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.RACK, false,
                        Duration.ofMillis(1_500)),
                traditional("power-rack-coupled", DatacenterDataInputMode.POWER_DRIVEN,
                        PowerInputGranularity.RACK, TemperatureInputGranularity.RACK, true,
                        Duration.ofMinutes(1)),
                traditional("temperature-aisle-legacy", DatacenterDataInputMode.TEMPERATURE_DRIVEN,
                        PowerInputGranularity.SERVER, TemperatureInputGranularity.AISLE, false,
                        Duration.ofMinutes(1)),
                new SingleRoomSiteScenario("utilization-coupled-site-format",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, true, Duration.ofMinutes(1),
                        DISTINCT_ROOM_CODE, true),
                new SingleRoomSiteScenario("utilization-legacy-without-room",
                        DatacenterDataInputMode.UTILIZATION_DRIVEN, PowerInputGranularity.SERVER,
                        TemperatureInputGranularity.RACK, false, Duration.ofMinutes(1),
                        null, false));
    }

    /** A scenario written as one traditional file that keeps the checked-in {@code ROOM-01} code. */
    private static SingleRoomSiteScenario traditional(String id, DatacenterDataInputMode mode,
            PowerInputGranularity powerGranularity, TemperatureInputGranularity temperatureGranularity,
            boolean coupledRoom, Duration step) {
        return new SingleRoomSiteScenario(id, mode, powerGranularity, temperatureGranularity, coupledRoom,
                step, FALLBACK_ROOM_CODE, false);
    }

    /** Returns the code the site ends up carrying, whether declared or supplied by the fallback. */
    RoomCode expectedRoomCode() {
        return new RoomCode(declaredRoomCode == null ? FALLBACK_ROOM_CODE : declaredRoomCode);
    }

    /** Returns whether this scenario's site code can only come from the fallback. */
    boolean reliesOnTheFallbackCode() {
        return declaredRoomCode == null;
    }

    /**
     * Writes this scenario's files under the given directory and returns where they landed.
     *
     * <p>The room body is customised once and written as the traditional file; a site-format scenario
     * then writes the very same node inside a {@code rooms} array, so the two files cannot drift.
     */
    Files write(Path directory) throws IOException {
        Objects.requireNonNull(directory, "directory cannot be null");
        ObjectNode room = customisedRoom();
        Path traditional = directory.resolve(id + ".json");
        java.nio.file.Files.writeString(traditional, room.toString());
        if (!siteFormat) return new Files(traditional, traditional);

        ObjectNode site = JsonMapper.builder().build().createObjectNode();
        site.put("name", SITE_NAME);
        ArrayNode rooms = site.putArray("rooms");
        rooms.add(room);
        Path sitePath = directory.resolve(id + "-site.json");
        java.nio.file.Files.writeString(sitePath, site.toString());
        return new Files(traditional, sitePath);
    }

    /** Returns the room body of this scenario, derived from the checked-in base configuration. */
    private ObjectNode customisedRoom() throws IOException {
        ObjectNode root = (ObjectNode) JsonMapper.builder().build()
                .readTree(java.nio.file.Files.readString(BASE));
        root.put("dataInputMode", mode.name());
        root.put("powerInputGranularity", powerGranularity.name());
        root.put("temperatureInputGranularity", temperatureGranularity.name());
        if (!coupledRoom) {
            root.remove("roomAirTemperature");
            // Dedicated rack cooling only exists for the coupled room pipeline.
            root.remove("rackCooling");
        }
        ObjectNode layout = (ObjectNode) root.get("layout");
        if (declaredRoomCode == null) layout.remove("room");
        else ((ObjectNode) layout.get("room")).put("code", declaredRoomCode);
        return root;
    }

    /** Where a scenario's two files landed; the same path twice when one file serves both readers. */
    record Files(Path traditional, Path site) {

        Files {
            Objects.requireNonNull(traditional, "traditional cannot be null");
            Objects.requireNonNull(site, "site cannot be null");
        }

        /** Returns whether both readers read the very same file. */
        boolean sharesOneFile() {
            return traditional.equals(site);
        }
    }

    /**
     * Returns the definition with a room identity added, and with nothing else touched.
     *
     * <p>A traditional file need not declare {@code layout.room}, but
     * {@link RoomScopedDatacenterDefinition} requires it, and the reference side needs a scoped
     * definition to build its input sources. This adds exactly that one piece of metadata. It reaches
     * nothing that simulates: {@code DatacenterFactory} and
     * {@code DatacenterSimulationCompositionFactory} never read {@code layout().room()}, and
     * {@code RoomInputSourceFactory.create(room, datacenter, seed)} reads only {@code room.definition()}
     * and the seed it is handed. {@link #withoutRoomIdentity(DatacenterDefinition)} is the inverse, so
     * a test can assert the round trip is the identity on every other component.
     *
     * @param definition definition read from a traditional file
     * @param code room code to declare
     * @param name room name to declare
     * @return the same definition carrying that room identity
     */
    static DatacenterDefinition withRoomIdentity(DatacenterDefinition definition, String code, String name) {
        Objects.requireNonNull(definition, "definition cannot be null");
        Objects.requireNonNull(code, "code cannot be null");
        return withRoom(definition, new RoomDefinition(code, name));
    }

    /** Returns the definition with its room identity removed, and with nothing else touched. */
    static DatacenterDefinition withoutRoomIdentity(DatacenterDefinition definition) {
        Objects.requireNonNull(definition, "definition cannot be null");
        return withRoom(definition, null);
    }

    /** Rebuilds a definition changing only {@code layout.room}. */
    private static DatacenterDefinition withRoom(DatacenterDefinition definition, RoomDefinition room) {
        DatacenterLayoutDefinition layout = new DatacenterLayoutDefinition(room,
                definition.layout().hotAisles(), definition.layout().racks());
        return new DatacenterDefinition(
                definition.name(),
                layout,
                definition.serverModels(),
                definition.servers(),
                definition.temperature(),
                definition.health(),
                definition.cooling(),
                definition.dataInputMode(),
                definition.powerInputGranularity(),
                definition.temperatureInputGranularity(),
                definition.roomAirTemperature(),
                definition.rackCooling(),
                definition.alertPolicy());
    }

    /**
     * Scopes a traditional definition to a room, normalising its identity only when it has none.
     *
     * @param definition definition read from a traditional file
     * @param code code to declare when the definition declares none
     * @return the scoped definition the input-source factory requires
     */
    static RoomScopedDatacenterDefinition scoped(DatacenterDefinition definition, String code) {
        Objects.requireNonNull(definition, "definition cannot be null");
        RoomDefinition room = definition.layout().room();
        if (room != null && room.code() != null && !room.code().isBlank())
            return new RoomScopedDatacenterDefinition(definition);
        return new RoomScopedDatacenterDefinition(
                withRoomIdentity(definition, code, room == null ? definition.name() : room.name()));
    }

    @Override
    public String toString() {
        return id;
    }
}

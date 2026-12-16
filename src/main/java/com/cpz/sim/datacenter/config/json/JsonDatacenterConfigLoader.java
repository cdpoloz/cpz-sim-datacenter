package com.cpz.sim.datacenter.config.json;

import com.cpz.sim.datacenter.config.DatacenterConfigException;
import com.cpz.sim.datacenter.config.DatacenterConfigLoader;
import com.cpz.sim.datacenter.config.DatacenterSiteConfigLoader;
import com.cpz.sim.datacenter.config.definition.*;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.input.PowerInputGranularity;
import com.cpz.sim.datacenter.input.TemperatureInputGranularity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Reads a datacenter configuration file in either of the two supported formats.
 *
 * <p><b>Traditional format.</b> The root object declares one room directly,
 * through {@code name}, {@code layout}, {@code serverModels}, {@code servers}
 * and the optional blocks. It declares no {@code rooms} property.
 *
 * <p><b>Site format.</b> The root object declares only {@code name} and a
 * non-empty {@code rooms} array. Each element is a complete traditional
 * definition with its own identity, and no element may nest another site.
 *
 * <p><b>Choosing a method.</b> The format is detected from the presence of the
 * root {@code rooms} property, whatever its value. {@link #load(Path)} returns
 * the single room of a traditional file and <em>rejects</em> a site file, so a
 * single-room consumer can never run part of a scenario in silence;
 * {@link #loadSite(Path)} accepts both, adapting a traditional file into a site
 * of one room. The root properties {@code rooms} and {@code additionalRooms}
 * are reserved on the traditional path for that reason. Other unknown root
 * properties of a traditional file keep being ignored, as before.
 *
 * <p><b>Room identity.</b> In the site format the only identity of a room is
 * {@code rooms[i].layout.room.code}. It must be an explicit, non-blank string:
 * it is never coerced from a number or a boolean, never trimmed and never
 * normalized. The {@code ROOM-01} fallback of
 * {@link DatacenterSiteDefinition#fromSingleRoom(DatacenterDefinition)} belongs
 * to the traditional adapter alone and is never applied to a site file.
 * Uniqueness and declaration order are owned by {@link DatacenterSiteDefinition}.
 *
 * <p><b>Errors.</b> Every failure of reading, structure, deserialization or
 * configuration invariant is reported as {@link DatacenterConfigException},
 * carrying the file path and, for a site, the zero-based {@code rooms[i]} index
 * and the room code when it is legible. One defective room invalidates the whole
 * load; no partial site is ever returned. This class performs no physical
 * validation and builds no simulation model.
 *
 * @author CPZ
 */
public final class JsonDatacenterConfigLoader implements DatacenterConfigLoader, DatacenterSiteConfigLoader {

    private static final TypeReference<List<RackDefinition>> RACKS_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<HotAisleDefinition>> HOT_AISLES_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<ServerModelDefinition>> SERVER_MODELS_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<ServerDefinition>> SERVERS_TYPE = new TypeReference<>() {
    };
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    /** Root properties a single room may declare, in the traditional format and inside {@code rooms}. */
    private static final List<String> ROOM_PROPERTIES = List.of(
            "name", "layout", "serverModels", "servers", "temperature", "health", "cooling",
            "dataInputMode", "powerInputGranularity", "temperatureInputGranularity",
            "roomAirTemperature", "rackCooling", "alertPolicy");

    /** Root properties the site format admits. */
    private static final List<String> SITE_PROPERTIES = List.of("name", "rooms");

    /**
     * Loads the single room declared by a traditional configuration file.
     *
     * @param path configuration file to read
     * @return the definition declared by that file, with no added metadata
     *
     * @throws NullPointerException if {@code path} is {@code null}
     * @throws DatacenterConfigException if the file cannot be read, its root is
     *         not an object, it declares the reserved {@code rooms} or
     *         {@code additionalRooms} property, or its content is invalid
     */
    @Override
    public DatacenterDefinition load(Path path) {
        Objects.requireNonNull(path, "path cannot be null");
        try (InputStream inputStream = Files.newInputStream(path)) {
            JsonNode root = readRoot(inputStream, path);
            rejectSiteRooms(root, path);
            rejectAdditionalRooms(root, path);
            return readDefinition(root, path);
        } catch (IOException exception) {
            throw new DatacenterConfigException("Could not load datacenter config from path: " + path, exception);
        }
    }

    /**
     * Loads a site from either supported format.
     *
     * <p>A traditional file becomes a site of one room through
     * {@link DatacenterSiteDefinition#fromSingleRoom(DatacenterDefinition)},
     * which is the only path that may apply the {@code ROOM-01} fallback. A site
     * file is read strictly: every room declares its own code.
     *
     * @param path configuration file to read
     * @return the site declared by that file
     *
     * @throws NullPointerException if {@code path} is {@code null}
     * @throws DatacenterConfigException if the file cannot be read, its root is
     *         not an object, it mixes both formats, it declares the reserved
     *         {@code additionalRooms} property, or any room is invalid
     */
    @Override
    public DatacenterSiteDefinition loadSite(Path path) {
        Objects.requireNonNull(path, "path cannot be null");
        try (InputStream inputStream = Files.newInputStream(path)) {
            JsonNode root = readRoot(inputStream, path);
            if (!root.has("rooms")) {
                rejectAdditionalRooms(root, path);
                return adaptSingleRoom(readDefinition(root, path), path);
            }
            return readSite(root, path);
        } catch (IOException exception) {
            throw new DatacenterConfigException("Could not load datacenter config from path: " + path, exception);
        }
    }

    /**
     * Adapts an already read traditional definition into a site of one room.
     *
     * <p>Reading and adapting are separate steps: a failure of the reader keeps its own
     * {@link DatacenterConfigException} and causal chain untouched, and only the invariants the
     * adapter checks on the data are translated here. The {@code name} precondition is verified
     * before delegating, so a {@code null} value is reported as the missing property it is instead
     * of surfacing as an unchecked failure; every other adapter invariant is reported with the
     * original exception kept as the direct cause.</p>
     *
     * @param definition definition read from a traditional file
     * @param path file the definition was read from, for the diagnostic
     * @return the site holding that single room
     *
     * @throws DatacenterConfigException if the definition cannot name the site or identify its room
     */
    private static DatacenterSiteDefinition adaptSingleRoom(DatacenterDefinition definition, Path path) {
        if (definition.name() == null)
            throw new DatacenterConfigException("Cannot adapt the traditional definition into a site:"
                    + " 'name' is required and must not be null: " + path);
        try {
            return DatacenterSiteDefinition.fromSingleRoom(definition);
        } catch (IllegalArgumentException exception) {
            throw new DatacenterConfigException("Cannot adapt the traditional definition into a site: "
                    + exception.getMessage() + ": " + path, exception);
        }
    }

    /** Parses the file once and requires a JSON object at the root. */
    private static JsonNode readRoot(InputStream inputStream, Path path) throws IOException {
        JsonNode root = JSON_MAPPER.readTree(inputStream);
        if (root == null || !root.isObject())
            throw new DatacenterConfigException("Datacenter config root must be a JSON object: " + path);
        return root;
    }

    /** Builds one room definition from its root node, shared by both formats. */
    private static DatacenterDefinition readDefinition(JsonNode root, Path path) throws IOException {
        return new DatacenterDefinition(
                readRequired(root, "name", path, String.class),
                readLayout(root, path),
                readRequired(root, "serverModels", path, SERVER_MODELS_TYPE),
                readRequired(root, "servers", path, SERVERS_TYPE),
                readOptionalTemperature(root, path),
                readOptionalHealth(root, path),
                readOptionalCooling(root, path),
                readOptionalDataInputMode(root, path),
                readOptionalPowerInputGranularity(root, path),
                readOptionalTemperatureInputGranularity(root, path),
                readOptionalRoomAirTemperature(root, path),
                readOptionalRackCooling(root, path),
                readOptionalAlertPolicy(root, path)
        );
    }

    /**
     * Rejects the reserved {@code rooms} property on the single-room path, by presence and whatever
     * its value, so a site is never loaded as one of its rooms.
     */
    private static void rejectSiteRooms(JsonNode root, Path path) {
        if (!root.has("rooms")) return;
        throw new DatacenterConfigException("Property 'rooms' declares a multi-room site, which load(Path)"
                + " does not read; use DatacenterSiteConfigLoader.loadSite(Path) instead: " + path);
    }

    /**
     * Rejects the reserved {@code additionalRooms} property on both paths. It was a discarded draft
     * of the site format, and leaving it unread would load part of a scenario in silence.
     */
    private static void rejectAdditionalRooms(JsonNode root, Path path) {
        if (!root.has("additionalRooms")) return;
        throw new DatacenterConfigException("Property 'additionalRooms' is reserved and not supported;"
                + " declare every room under 'rooms' in the site format: " + path);
    }

    /** Reads the strict site format, whose root admits only {@code name} and {@code rooms}. */
    private static DatacenterSiteDefinition readSite(JsonNode root, Path path) throws IOException {
        rejectUnknownProperties(root, SITE_PROPERTIES, "site", path);
        JsonNode nameNode = requireProperty(root, "name", path);
        if (!nameNode.isTextual() || nameNode.textValue().isBlank())
            throw new DatacenterConfigException("Site 'name' must be a non-blank string: " + path);
        JsonNode roomsNode = requireProperty(root, "rooms", path);
        if (!roomsNode.isArray())
            throw new DatacenterConfigException("'rooms' must be an array of room objects: " + path);
        if (roomsNode.isEmpty())
            throw new DatacenterConfigException("'rooms' must declare at least one room: " + path);
        List<RoomScopedDatacenterDefinition> rooms = new ArrayList<>(roomsNode.size());
        for (int index = 0; index < roomsNode.size(); index++)
            rooms.add(readRoom(roomsNode.get(index), index, path));
        try {
            return new DatacenterSiteDefinition(nameNode.textValue(), rooms);
        } catch (IllegalArgumentException exception) {
            throw new DatacenterConfigException(exception.getMessage() + ": " + path, exception);
        }
    }

    /**
     * Reads one element of {@code rooms}, which is a complete room definition carrying its identity.
     *
     * <p>Identity is checked before the rest of the room is deserialized, so a missing or coerced
     * code is reported as such instead of as a deserialization failure. Every failure raised while
     * reading the room is re-thrown with its {@code rooms[i]} context and keeps the original as its
     * cause.</p>
     */
    private static RoomScopedDatacenterDefinition readRoom(JsonNode element, int index, Path path) {
        String context = roomContext(element, index);
        if (element == null || element.isNull())
            throw new DatacenterConfigException(context + " cannot be null: " + path);
        if (!element.isObject())
            throw new DatacenterConfigException(context + " must be an object: " + path);
        rejectUnknownProperties(element, ROOM_PROPERTIES, context, path);
        requireExplicitRoomCode(element, context, path);
        try {
            return new RoomScopedDatacenterDefinition(readDefinition(element, path));
        } catch (DatacenterConfigException exception) {
            throw new DatacenterConfigException(context + " is invalid: " + exception.getMessage(), exception);
        } catch (IOException exception) {
            throw new DatacenterConfigException(context + " could not be read: " + exception.getMessage()
                    + ": " + path, exception);
        }
    }

    /** Names a room by its index, adding its declared code when that code is legible. */
    private static String roomContext(JsonNode element, int index) {
        String context = "rooms[" + index + "]";
        if (element == null || !element.isObject()) return context;
        JsonNode layout = element.get("layout");
        JsonNode room = layout == null ? null : layout.get("room");
        JsonNode code = room == null ? null : room.get("code");
        if (code == null || !code.isTextual() || code.textValue().isBlank()) return context;
        return context + " (room code '" + code.textValue() + "')";
    }

    /**
     * Requires the declared room code to be an explicit, non-blank string, never coerced.
     *
     * <p>A missing or non-object {@code layout} is left to the shared reader, which already reports
     * it with the wording every other configuration error uses.</p>
     */
    private static void requireExplicitRoomCode(JsonNode element, String context, Path path) {
        JsonNode layout = element.get("layout");
        if (layout == null || !layout.isObject()) return;
        JsonNode room = layout.get("room");
        if (room == null || room.isNull())
            throw new DatacenterConfigException(context
                    + ".layout.room is required: a room of a site declares its own code: " + path);
        JsonNode code = room.get("code");
        if (code == null || code.isNull())
            throw new DatacenterConfigException(context
                    + ".layout.room.code is required: a room of a site declares its own code: " + path);
        if (!code.isTextual())
            throw new DatacenterConfigException(context + ".layout.room.code must be a string, not "
                    + code.getNodeType().name() + ": " + path);
        if (code.textValue().isBlank())
            throw new DatacenterConfigException(context + ".layout.room.code cannot be blank: " + path);
    }

    private static com.cpz.sim.datacenter.health.ServerAlertPolicy readOptionalAlertPolicy(JsonNode root, Path path)
            throws IOException {
        JsonNode block = root.get("alertPolicy");
        if (block == null) return com.cpz.sim.datacenter.health.ServerAlertPolicy.defaults();
        requireObject(block, "alertPolicy", path);
        rejectUnknownProperties(block, List.of("highUtilizationEnabled"), "alertPolicy", path);
        JsonNode enabled = block.get("highUtilizationEnabled");
        if (enabled == null || !enabled.isBoolean())
            throw new DatacenterConfigException("alertPolicy.highUtilizationEnabled must be an explicit boolean: " + path);
        return JSON_MAPPER.treeToValue(block, com.cpz.sim.datacenter.health.ServerAlertPolicy.class);
    }

    private static DatacenterLayoutDefinition readLayout(JsonNode root, Path path) throws IOException {
        JsonNode layoutNode = requireProperty(root, "layout", path);
        if (layoutNode.isNull())
            throw new DatacenterConfigException("Layout block cannot be null in datacenter config: " + path);
        if (!layoutNode.isObject())
            throw new DatacenterConfigException("Layout block must be an object in datacenter config: " + path);

        rejectUnknownProperties(layoutNode, List.of("room", "hotAisles", "racks"), "layout", path);

        return new DatacenterLayoutDefinition(
                readOptionalRoom(layoutNode, path),
                readOptionalHotAisles(layoutNode, path),
                readRequired(layoutNode, "racks", path, RACKS_TYPE)
        );
    }

    private static RackCoolingConfigDefinition readOptionalRackCooling(JsonNode root, Path path) throws IOException {
        JsonNode block = root.get("rackCooling");
        if (block == null) return null;
        requireObject(block, "rackCooling", path);
        rejectUnknownProperties(block, List.of("airDensityKilogramsPerCubicMeter",
                "airSpecificHeatJoulesPerKilogramKelvin", "units"), "rackCooling", path);
        requireFiniteNumber(block, "airDensityKilogramsPerCubicMeter", "rackCooling", path);
        requireFiniteNumber(block, "airSpecificHeatJoulesPerKilogramKelvin", "rackCooling", path);
        JsonNode units = requireProperty(block, "units", path);
        if (!units.isArray())
            throw new DatacenterConfigException("rackCooling.units must be an array: " + path);
        List<String> numberFields = List.of("initialAirTemperatureCelsius",
                "effectiveAirThermalCapacityJoulesPerCelsius", "roomHeatTransferWattsPerCelsius",
                "ratedAirflowCubicMetersPerSecond", "ratedCoolingCapacityWatts",
                "supplyAirTemperatureCelsius", "ratedElectricalPowerWatts");
        List<String> textFields = List.of("code", "column", "rackCode", "heatRejectionDestination");
        List<String> allowed = new java.util.ArrayList<>(numberFields);
        allowed.addAll(textFields);
        allowed.add("initiallyEnabled");
        for (int i = 0; i < units.size(); i++) {
            JsonNode unit = units.get(i);
            String context = "rackCooling.units[" + i + "]";
            requireObject(unit, context, path);
            rejectUnknownProperties(unit, allowed, context, path);
            for (String field : numberFields) requireFiniteNumber(unit, field, context, path);
            for (String field : textFields) {
                if (!requireProperty(unit, field, path).isTextual())
                    throw new DatacenterConfigException(context + "." + field + " must be a string: " + path);
            }
            if (!requireProperty(unit, "initiallyEnabled", path).isBoolean())
                throw new DatacenterConfigException(context + ".initiallyEnabled must be a boolean: " + path);
        }
        return JSON_MAPPER.readValue(block.traverse(JSON_MAPPER), RackCoolingConfigDefinition.class);
    }

    private static void requireObject(JsonNode node, String context, Path path) {
        if (!node.isObject())
            throw new DatacenterConfigException(context + " must be a non-null object: " + path);
    }

    private static void requireFiniteNumber(JsonNode node, String field, String context, Path path) {
        JsonNode value = requireProperty(node, field, path);
        if (!value.isNumber() || !Double.isFinite(value.doubleValue()))
            throw new DatacenterConfigException(context + "." + field + " must be a finite number: " + path);
    }

    private static RoomAirTemperatureOptionsDefinition readOptionalRoomAirTemperature(JsonNode root, Path path) {
        JsonNode node = root.get("roomAirTemperature");
        if (node == null) return null;
        if (!node.isObject())
            throw new DatacenterConfigException("roomAirTemperature must be a non-null object in datacenter config: " + path);
        List<String> fields = List.of(
                "initialTemperatureCelsius",
                "effectiveThermalCapacityJoulesPerCelsius",
                "environmentTemperatureCelsius",
                "environmentHeatTransferWattsPerCelsius"
        );
        rejectUnknownProperties(node, fields, "roomAirTemperature", path);
        for (String field : fields) {
            JsonNode value = requireProperty(node, field, path);
            if (!value.isNumber() || !Double.isFinite(value.doubleValue()))
                throw new DatacenterConfigException("roomAirTemperature." + field
                        + " must be a finite number in datacenter config: " + path);
        }
        return new RoomAirTemperatureOptionsDefinition(
                node.get(fields.get(0)).doubleValue(),
                node.get(fields.get(1)).doubleValue(),
                node.get(fields.get(2)).doubleValue(),
                node.get(fields.get(3)).doubleValue()
        );
    }

    private static TemperatureSystemOptionsDefinition readOptionalTemperature(JsonNode root, Path path) throws IOException {
        JsonNode temperatureNode = root.get("temperature");
        if (temperatureNode == null) return null;
        if (temperatureNode.isNull())
            throw new DatacenterConfigException("Temperature block cannot be null in datacenter config: " + path);
        return JSON_MAPPER.readValue(temperatureNode.traverse(JSON_MAPPER), TemperatureSystemOptionsDefinition.class);
    }

    private static RoomDefinition readOptionalRoom(JsonNode root, Path path) throws IOException {
        JsonNode roomNode = root.get("room");
        if (roomNode == null) return null;
        if (roomNode.isNull())
            throw new DatacenterConfigException("Room block cannot be null in datacenter config: " + path);
        return JSON_MAPPER.readValue(roomNode.traverse(JSON_MAPPER), RoomDefinition.class);
    }

    private static List<HotAisleDefinition> readOptionalHotAisles(JsonNode root, Path path) throws IOException {
        JsonNode hotAislesNode = root.get("hotAisles");
        if (hotAislesNode == null) return null;
        if (hotAislesNode.isNull())
            throw new DatacenterConfigException("layout.hotAisles cannot be null in datacenter config: " + path);
        return JSON_MAPPER.readValue(hotAislesNode.traverse(JSON_MAPPER), HOT_AISLES_TYPE);
    }

    private static HealthSystemOptionsDefinition readOptionalHealth(JsonNode root, Path path) throws IOException {
        JsonNode healthNode = root.get("health");
        if (healthNode == null) return null;
        if (healthNode.isNull())
            throw new DatacenterConfigException("Health block cannot be null in datacenter config: " + path);
        requireObject(healthNode, "health", path);
        rejectUnknownProperties(healthNode, List.of("utilization", "temperatureCelsius", "criticalTemperatureCelsius"), "health", path);
        JsonNode critical = healthNode.get("criticalTemperatureCelsius");
        if (critical != null) requireObject(critical, "health.criticalTemperatureCelsius", path);
        return new HealthSystemOptionsDefinition(
                readRequired(healthNode, "utilization", path, HealthThresholdDefinition.class),
                readRequired(healthNode, "temperatureCelsius", path, HealthThresholdDefinition.class),
                critical == null ? null : JSON_MAPPER.readValue(critical.traverse(JSON_MAPPER), HealthThresholdDefinition.class));
    }

    private static CoolingConfigDefinition readOptionalCooling(JsonNode root, Path path) throws IOException {
        JsonNode coolingNode = root.get("cooling");
        if (coolingNode == null) return null;
        if (coolingNode.isNull()) throw new DatacenterConfigException("Cooling block cannot be null in datacenter config: " + path);
        return JSON_MAPPER.readValue(coolingNode.traverse(JSON_MAPPER), CoolingConfigDefinition.class);
    }

    private static DatacenterDataInputMode readOptionalDataInputMode(JsonNode root, Path path) {
        JsonNode modeNode = root.get("dataInputMode");
        if (modeNode == null) return DatacenterDataInputMode.UTILIZATION_DRIVEN;
        if (modeNode.isNull())
            throw new DatacenterConfigException("dataInputMode cannot be null in datacenter config: " + path);
        if (!modeNode.isTextual())
            throw new DatacenterConfigException("dataInputMode must be a string in datacenter config: " + path);
        try {
            return DatacenterDataInputMode.valueOf(modeNode.textValue());
        } catch (IllegalArgumentException exception) {
            throw new DatacenterConfigException(
                    "Unknown dataInputMode '" + modeNode.textValue() + "' in datacenter config: " + path,
                    exception
            );
        }
    }

    private static PowerInputGranularity readOptionalPowerInputGranularity(JsonNode root, Path path) {
        JsonNode granularityNode = root.get("powerInputGranularity");
        if (granularityNode == null) return PowerInputGranularity.SERVER;
        if (granularityNode.isNull())
            throw new DatacenterConfigException("powerInputGranularity cannot be null in datacenter config: " + path);
        if (!granularityNode.isTextual())
            throw new DatacenterConfigException("powerInputGranularity must be a string in datacenter config: " + path);
        try {
            return PowerInputGranularity.valueOf(granularityNode.textValue());
        } catch (IllegalArgumentException exception) {
            throw new DatacenterConfigException(
                    "Unknown powerInputGranularity '" + granularityNode.textValue() + "' in datacenter config: " + path,
                    exception
            );
        }
    }

    private static TemperatureInputGranularity readOptionalTemperatureInputGranularity(JsonNode root, Path path) {
        JsonNode granularityNode = root.get("temperatureInputGranularity");
        if (granularityNode == null) return TemperatureInputGranularity.RACK;
        if (granularityNode.isNull())
            throw new DatacenterConfigException("temperatureInputGranularity cannot be null in datacenter config: " + path);
        if (!granularityNode.isTextual())
            throw new DatacenterConfigException("temperatureInputGranularity must be a string in datacenter config: " + path);
        try {
            return TemperatureInputGranularity.valueOf(granularityNode.textValue());
        } catch (IllegalArgumentException exception) {
            throw new DatacenterConfigException(
                    "Unknown temperatureInputGranularity '" + granularityNode.textValue() + "' in datacenter config: " + path,
                    exception
            );
        }
    }

    private static <T> T readRequired(JsonNode root, String propertyName, Path path, Class<T> type) throws IOException {
        JsonNode node = requireProperty(root, propertyName, path);
        return JSON_MAPPER.readValue(node.traverse(JSON_MAPPER), type);
    }

    private static <T> T readRequired(JsonNode root, String propertyName, Path path, TypeReference<T> type) throws IOException {
        JsonNode node = requireProperty(root, propertyName, path);
        return JSON_MAPPER.readValue(node.traverse(JSON_MAPPER), type);
    }

    private static JsonNode requireProperty(JsonNode root, String propertyName, Path path) {
        JsonNode node = root.get(propertyName);
        if (node == null)
            throw new DatacenterConfigException("Missing required property '" + propertyName + "' in datacenter config: " + path);
        return node;
    }

    private static void rejectUnknownProperties(
            JsonNode node,
            List<String> allowedProperties,
            String blockName,
            Path path
    ) {
        node.fieldNames().forEachRemaining(propertyName -> {
            if (!allowedProperties.contains(propertyName))
                throw new DatacenterConfigException(
                        "Unrecognized property '" + propertyName + "' in " + blockName
                                + " block of datacenter config: " + path
                );
        });
    }

}

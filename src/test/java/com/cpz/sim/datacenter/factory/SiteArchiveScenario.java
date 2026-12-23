package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * The isolated fixture the archive tests of MS06f.2 run on, written as a real site file.
 *
 * <p>It is the shape MS06a.1.1 needed in order to catch an identity bug and nothing more: two
 * rooms, eight columns, two racks per column and twelve occupied slots in every rack. The rack
 * codes {@code R01} and {@code R02} therefore repeat in all eight columns of both rooms, which is
 * the whole point - a rack code is unique inside a column, not inside a room, and a server code is
 * unique inside a room, not inside a site. A query that forgets that returns eight racks where it
 * should return one.
 *
 * <p>Both rooms are identical in shape and differ only in their code, so a query that reaches into
 * the wrong room comes back with the right number of rows and the wrong values, which is the
 * failure worth catching.
 *
 * @author CPZ
 */
final class SiteArchiveScenario {

    private static final Path BASE = Path.of("src/test/resources/datacenter/composition-datacenter.json");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static final List<String> COLUMNS =
            List.of("C01", "C02", "C03", "C04", "C05", "C06", "C07", "C08");
    static final List<String> RACKS = List.of("R01", "R02");
    static final int SLOTS_PER_RACK = 12;
    static final int SERVERS_PER_ROOM = 192;

    private SiteArchiveScenario() {
        throw new AssertionError("SiteArchiveScenario is a fixture and is not instantiable");
    }

    /**
     * Writes the two-room site into a directory and loads it.
     *
     * @param directory where to write the file
     * @return the site definition
     */
    static DatacenterSiteDefinition write(Path directory) {
        Objects.requireNonNull(directory, "directory cannot be null");
        try {
            Files.createDirectories(directory);
            ObjectNode base = (ObjectNode) MAPPER.readTree(Files.readString(BASE,
                    StandardCharsets.UTF_8));
            ObjectNode site = MAPPER.createObjectNode();
            site.put("name", "MS06f.2 archive site");
            ArrayNode rooms = site.putArray("rooms");
            rooms.add(room(base, "ROOM-01"));
            rooms.add(room(base, "ROOM-02"));
            Path file = directory.resolve("archive-site.json");
            Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(site), StandardCharsets.UTF_8);
            return new JsonDatacenterConfigLoader().loadSite(file);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** @return how many server rows one tick of one room produces */
    static int serversPerRoom() {
        return COLUMNS.size() * RACKS.size() * SLOTS_PER_RACK;
    }

    private static ObjectNode room(ObjectNode base, String roomCode) {
        ObjectNode room = base.deepCopy();
        room.put("name", roomCode);
        ObjectNode layout = MAPPER.createObjectNode();
        ObjectNode roomNode = layout.putObject("room");
        roomNode.put("code", roomCode);
        roomNode.put("name", roomCode);
        ArrayNode aisles = layout.putArray("hotAisles");
        for (int index = 0; index < COLUMNS.size(); index += 2) {
            ObjectNode aisle = aisles.addObject();
            aisle.put("code", String.format("HA%02d", index / 2 + 1));
            ArrayNode columns = aisle.putArray("columns");
            columns.add(COLUMNS.get(index));
            columns.add(COLUMNS.get(index + 1));
        }
        ArrayNode racks = layout.putArray("racks");
        ArrayNode servers = MAPPER.createArrayNode();
        String modelCode = base.get("serverModels").get(0).get("modelCode").asText();
        for (String column : COLUMNS)
            for (String rackCode : RACKS) {
                ObjectNode rack = racks.addObject();
                rack.put("code", rackCode);
                rack.put("column", column);
                rack.put("row", "ROW-" + column + "-" + rackCode);
                ArrayNode slots = rack.putArray("slots");
                for (int slot = 1; slot <= SLOTS_PER_RACK; slot++) {
                    String slotCode = String.format("S%02d", slot);
                    slots.add(slotCode);
                    ObjectNode server = servers.addObject();
                    server.put("column", column);
                    server.put("rackCode", rackCode);
                    server.put("slot", slotCode);
                    server.put("modelCode", modelCode);
                    server.put("status", "OK");
                    server.put("role", "GENERAL_PURPOSE");
                }
            }
        room.set("layout", layout);
        room.set("servers", servers);
        room.set("cooling", cooling(base));
        room.remove("rackCooling");
        return room;
    }

    private static ObjectNode cooling(ObjectNode base) {
        ObjectNode cooling = MAPPER.createObjectNode();
        ArrayNode zones = cooling.putArray("zones");
        for (String column : COLUMNS) {
            ObjectNode zone = zones.addObject();
            zone.put("code", "ZONE-" + column);
            zone.putArray("columns").add(column);
            ArrayNode rackCodes = zone.putArray("rackCodes");
            for (String rackCode : RACKS) rackCodes.add(rackCode);
        }
        JsonNode baseCooling = base.get("cooling");
        cooling.set("supplyUnits", units(baseCooling.get("supplyUnits")));
        cooling.set("exhaustUnits", units(baseCooling.get("exhaustUnits")));
        cooling.set("options", baseCooling.get("options").deepCopy());
        return cooling;
    }

    private static ArrayNode units(JsonNode baseUnits) {
        ArrayNode units = MAPPER.createArrayNode();
        for (JsonNode baseUnit : baseUnits) {
            ObjectNode unit = baseUnit.deepCopy();
            unit.put("initiallyEnabled", true);
            ArrayNode influences = unit.putArray("influences");
            for (String column : COLUMNS) {
                ObjectNode influence = influences.addObject();
                influence.put("zoneCode", "ZONE-" + column);
                influence.put("weight", 1.0 / COLUMNS.size());
            }
            units.add(unit);
        }
        return units;
    }
}

package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The copy of how a run was set up, kept beside what it produced.
 *
 * <p>D14 asks that the original configuration be preserved per run. The {@code run} section of
 * each archived unit repeats the names and the seed of its own room, which is enough to read that
 * unit and not enough to run the site again: it says nothing about the racks, the servers, the
 * cooling or the thermal parameters. This is the rest of it - one document per run, holding the
 * <b>whole</b> site declaration, the step, the period and every room's effective seed.
 *
 * <h2>It does not depend on a file having existed</h2>
 * <p>The declaration is serialised from the definition the run was actually assembled from, so a
 * site built in code is preserved exactly like one loaded from JSON. Nothing here records a path:
 * a scenario does not have to come from a file, and a file that existed may not exist later.
 *
 * <h2>The body is the schema the loader already reads</h2>
 * <p>{@code site} is written in the very shape {@code JsonDatacenterConfigLoader.loadSite} accepts,
 * so recovering a run means handing that member to the loader. No new schema is imposed on anyone:
 * the envelope around it carries only what the envelope is for.
 *
 * <h2>Verifiable, and only what is there</h2>
 * <p>The first line names the format, its version and the SHA-256 of everything after it, so a
 * document that was truncated or edited is refused rather than used. Absent blocks stay absent: a
 * definition with no health section is written without one, never with a null, because inventing a
 * default here would turn "the run did not configure this" into "the run configured this".
 *
 * @param runId        the run this describes
 * @param siteName     the name the site declaration carries
 * @param timeStep     the step every room advanced with
 * @param periodLength how much simulated time one archived unit covers
 * @param globalSeed   the seed the room seeds were derived from
 * @param roomSeeds    the effective seed of each room, in declared order
 * @param siteJson     the site declaration, in the shape the loader reads
 */
record SiteRunConfiguration(
        String runId,
        String siteName,
        Duration timeStep,
        Duration periodLength,
        long globalSeed,
        Map<RoomCode, Long> roomSeeds,
        String siteJson
) {

    /** The version of this document's envelope. */
    static final int VERSION = 1;

    /** The magic that opens the document. */
    static final String MAGIC = "cpz-sim-datacenter-run-configuration";

    /** The name the document is published under inside the run's directory. */
    static final String FILE_NAME = "run-configuration.json";

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();

    SiteRunConfiguration {
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(siteName, "siteName cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(periodLength, "periodLength cannot be null");
        Objects.requireNonNull(siteJson, "siteJson cannot be null");
        roomSeeds = Map.copyOf(Objects.requireNonNull(roomSeeds, "roomSeeds cannot be null"));
        if (siteJson.isBlank()) throw new IllegalArgumentException("siteJson cannot be blank");
    }

    /**
     * Reads how a run was set up.
     *
     * @param site       the declaration the run was assembled from
     * @param identity   the names of the run
     * @param seedPolicy the seeds its rooms were built from
     * @param policy     where it writes and how long a period lasts
     * @return the configuration of that run
     */
    static SiteRunConfiguration of(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy) {
        Objects.requireNonNull(site, "site cannot be null");
        Objects.requireNonNull(identity, "identity cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        Objects.requireNonNull(policy, "policy cannot be null");
        Map<RoomCode, Long> seeds = new LinkedHashMap<>();
        for (RoomCode room : identity.roomCodes()) seeds.put(room, seedPolicy.seedFor(room));
        return new SiteRunConfiguration(identity.runId(), site.name(), identity.timeStep(),
                policy.periodLength(), seedPolicy.globalSeed(), seeds, siteDocument(site));
    }

    /**
     * The whole document, first line included.
     *
     * @return the text to publish
     */
    String document() {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("runId", runId);
        envelope.put("siteName", siteName);
        envelope.put("timeStepNanos", timeStep.toNanos());
        envelope.put("periodNanos", periodLength.toNanos());
        envelope.put("globalSeed", globalSeed);
        ArrayNode seeds = envelope.putArray("roomSeeds");
        roomSeeds.forEach((room, seed) -> {
            ObjectNode entry = seeds.addObject();
            entry.put("roomCode", room.value());
            entry.put("seed", seed);
        });
        envelope.set("site", read(siteJson));
        String body = write(envelope);
        return "#" + MAGIC + " " + VERSION + " " + digestOf(body) + "\n" + body + "\n";
    }

    /**
     * Reads a document back and checks it says what it was written as.
     *
     * @param document the whole text, first line included
     * @return what it describes
     * @throws SiteArchiveException if it is not one of these documents, is of an unknown version,
     *                              or its body no longer matches its digest
     */
    static SiteRunConfiguration parse(String document) {
        Objects.requireNonNull(document, "document cannot be null");
        int firstBreak = document.indexOf('\n');
        if (firstBreak < 0)
            throw new SiteArchiveException("a run configuration needs a header line and a body");
        String header = document.substring(0, firstBreak);
        String body = document.substring(firstBreak + 1);
        if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        String[] parts = header.split(" ");
        if (parts.length != 3 || !parts[0].equals("#" + MAGIC))
            throw new SiteArchiveException("this is not a run configuration of this archive: "
                    + header);
        int version;
        try {
            version = Integer.parseInt(parts[1]);
        } catch (NumberFormatException malformed) {
            throw new SiteArchiveException("a run configuration must say which version it is: "
                    + header, malformed);
        }
        if (version != VERSION)
            throw new SiteArchiveException("this run configuration is version " + version
                    + " and this reader knows version " + VERSION + "; it will not guess");
        String found = digestOf(body);
        if (!found.equals(parts[2]))
            throw new SiteArchiveException("this run configuration no longer matches its own"
                    + " digest: the header says " + parts[2] + " and the body is " + found);

        JsonNode envelope = read(body);
        Map<RoomCode, Long> seeds = new LinkedHashMap<>();
        for (JsonNode entry : envelope.path("roomSeeds"))
            seeds.put(new RoomCode(entry.path("roomCode").asText()), entry.path("seed").asLong());
        return new SiteRunConfiguration(
                envelope.path("runId").asText(),
                envelope.path("siteName").asText(),
                Duration.ofNanos(envelope.path("timeStepNanos").asLong()),
                Duration.ofNanos(envelope.path("periodNanos").asLong()),
                envelope.path("globalSeed").asLong(),
                seeds,
                write(envelope.path("site")));
    }

    /**
     * The seed one room was built from.
     *
     * @param room the room to read
     * @return its effective seed
     * @throws IllegalArgumentException if the run had no such room
     */
    long seedOf(RoomCode room) {
        Long seed = roomSeeds.get(Objects.requireNonNull(room, "room cannot be null"));
        if (seed == null)
            throw new IllegalArgumentException("this run has no room '" + room.value() + "'");
        return seed;
    }

    // The site declaration

    /**
     * Writes the site in the shape the loader reads.
     *
     * <p>Most of a definition is records, which serialise by themselves. {@code racks} and
     * {@code servers} are not: they are hand-written classes whose accessors are not bean getters,
     * so Jackson sees nothing in them and would write two arrays of empty objects. They are
     * written here field by field, under exactly the names their deserialisers accept, and an
     * optional field is written only when the definition actually has it.
     */
    private static String siteDocument(DatacenterSiteDefinition site) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("name", site.name());
        ArrayNode rooms = root.putArray("rooms");
        for (RoomScopedDatacenterDefinition room : site.rooms()) rooms.add(roomNode(room.definition()));
        return write(root);
    }

    private static ObjectNode roomNode(DatacenterDefinition definition) {
        ObjectNode room = MAPPER.valueToTree(definition);
        ObjectNode layout = (ObjectNode) room.get("layout");
        if (layout != null && definition.layout().racks() != null) {
            ArrayNode racks = MAPPER.createArrayNode();
            for (RackDefinition rack : definition.layout().racks()) racks.add(rackNode(rack));
            layout.set("racks", racks);
        }
        if (definition.servers() != null) {
            ArrayNode servers = MAPPER.createArrayNode();
            for (ServerDefinition server : definition.servers()) servers.add(serverNode(server));
            room.set("servers", servers);
        }
        return room;
    }

    private static ObjectNode rackNode(RackDefinition rack) {
        ObjectNode node = MAPPER.createObjectNode();
        putIfPresent(node, "code", rack.code());
        putIfPresent(node, "column", rack.column());
        putIfPresent(node, "row", rack.row());
        if (rack.hasSlotCount() && rack.slotCount() != null) node.put("slotCount", rack.slotCount());
        if (rack.hasSlots() && rack.slots() != null) {
            ArrayNode slots = node.putArray("slots");
            rack.slots().forEach(slots::add);
        }
        return node;
    }

    private static ObjectNode serverNode(ServerDefinition server) {
        ObjectNode node = MAPPER.createObjectNode();
        putIfPresent(node, "column", server.column());
        putIfPresent(node, "rackCode", server.rackCode());
        putIfPresent(node, "slot", server.slot());
        putIfPresent(node, "modelCode", server.modelCode());
        putIfPresent(node, "status", server.status());
        if (server.role() != null) node.put("role", server.role().name());
        node.put("workloadFactor", server.workloadFactor());
        return node;
    }

    private static void putIfPresent(ObjectNode node, String name, String value) {
        if (value != null) node.put(name, value);
    }

    // Text

    private static String write(JsonNode node) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException impossible) {
            throw new SiteArchiveException("a run configuration could not be written", impossible);
        }
    }

    private static JsonNode read(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException malformed) {
            throw new SiteArchiveException("a run configuration holds text that is not JSON",
                    malformed);
        }
    }

    private static String digestOf(String body) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is required to verify a run configuration",
                    missing);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte octet : digest.digest(body.getBytes(StandardCharsets.UTF_8)))
            hex.append(String.format("%02x", octet));
        return hex.toString();
    }
}
